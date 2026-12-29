package instructive.analyse;

import instructive.analyse.MemoryOrderingModel.Ordering;
import instructive.disassemble.Instruction;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.ToLongFunction;

/**
 * Flags hot loops with atomic updates, fences, or acquire loads and release stores in
 * them, as {@code Atomic*}, {@code LongAdder} and volatile fields accessed inside a loop
 * compile to. It reports where these instructions execute and the samples on them, not
 * whether the program needs them on every iteration.
 *
 * <p>The {@link MemoryOrderingModel} says which instructions are which. Each such access
 * belongs to the smallest loop containing it that isn't the hardware retry loop of the
 * access itself (an AArch64 load/store-exclusive pair without LSE); a loop is reported if
 * it has at least {@code minimumShare} of the method's samples, or always without
 * samples. Accesses outside loops aren't reported.
 *
 * <p>Each finding has the samples on the accesses, counting some instructions after each
 * too, in its block, since that is where a stalled access's samples tend to land: the next
 * one, or for an atomic update, whose result the code after it waits for, the next {@value
 * #UPDATE_LANDING_INSTRUCTIONS}. On an M2 a {@code casal}'s samples land on the {@code cmp}
 * after it (the {@code casal} 0, the {@code cmp} 20+); on a GitHub Actions arm64 runner,
 * one further, on the {@code cset} after the {@code cmp}, with none on the {@code casal}
 * or the {@code cmp} ({@code atomic-boolean-cas-ci.tsv}). Acquire loads and release
 * stores have no such consumers, and C2 can put one every few instructions (an unrolled
 * {@code AtomicBoolean.set}), where a wider window would count the whole loop. Uncontended
 * on one thread, acquire loads and release stores are cheap on recent cores and have few
 * samples, while atomic updates have most of the loop's. On x86, volatile loads and
 * stores are plain moves, so only the atomic updates and fences show.
 *
 * <p>Findings come with the most samples on their accesses first, then the hottest loops.
 */
public final class FetchInLoopRule {

    /**
     * How many instructions after an atomic update, in its block, its samples are counted
     * on as well as its own; one for the other accesses.
     */
    public static final int UPDATE_LANDING_INSTRUCTIONS = 3;

    /** The default share of the method's samples a loop needs before it is reported. */
    public static final double DEFAULT_MINIMUM_SHARE = 0.1;

    private final MemoryOrderingModel model;
    private final double minimumShare;

    public FetchInLoopRule(MemoryOrderingModel model) {
        this(model, DEFAULT_MINIMUM_SHARE);
    }

    public FetchInLoopRule(MemoryOrderingModel model, double minimumShare) {
        if (!(minimumShare >= 0 && minimumShare <= 1)) {
            throw new IllegalArgumentException("minimum share not in [0, 1]: " + minimumShare);
        }
        this.model = Objects.requireNonNull(model);
        this.minimumShare = minimumShare;
    }

    /** Every loop in {@code instructions} with atomic or ordered accesses, ignoring samples. */
    public List<FetchInLoop> apply(List<Instruction> instructions) {
        return apply(instructions, instruction -> 0);
    }

    /** The hot loops in {@code instructions}, which must be in address order, with atomic or ordered accesses. */
    public List<FetchInLoop> apply(List<Instruction> instructions, ToLongFunction<Instruction> sampleCount) {
        return apply(MethodGraphs.of(instructions, null), sampleCount);
    }

    /** As {@link #apply(List, ToLongFunction)}, on graphs shared with other rules. */
    public List<FetchInLoop> apply(MethodGraphs graphs, ToLongFunction<Instruction> sampleCount) {
        ControlFlowGraph controlFlow = graphs.controlFlow();
        List<Instruction> code = controlFlow.instructions();
        long[] samples = new long[code.size()];
        long total = 0;
        for (int i = 0; i < code.size(); i++) {
            samples[i] = sampleCount.applyAsLong(code.get(i));
            total += samples[i];
        }

        // Each loop's instructions, and whether it's a retry loop.
        List<ControlFlowGraph.Loop> loops = controlFlow.loops();
        int[][] bodies = new int[loops.size()][];
        boolean[] retry = new boolean[loops.size()];
        for (int loop = 0; loop < loops.size(); loop++) {
            BitSet inLoop = new BitSet();
            BitSet blocks = loops.get(loop).blocks();
            for (int block = blocks.nextSetBit(0); block >= 0; block = blocks.nextSetBit(block + 1)) {
                ControlFlowGraph.BasicBlock basicBlock = controlFlow.blocks().get(block);
                inLoop.set(basicBlock.start(), basicBlock.end());
            }
            // Ascending.
            int[] body = inLoop.stream().toArray();
            bodies[loop] = body;
            retry[loop] = model.isRetryLoop(java.util.Arrays.stream(body).mapToObj(code::get).toList());
        }

        // Each access, in the smallest loop containing it that isn't its own retry loop.
        // By loop, its accesses; the loops in the order of their first access.
        BitSet[] accessesByLoop = new BitSet[loops.size()];
        int[] loopOrder = new int[loops.size()];
        int loopsWithAccesses = 0;
        Ordering[] orderings = new Ordering[code.size()];
        for (int i = 0; i < code.size(); i++) {
            Optional<Ordering> ordering = model.classify(code.get(i));
            if (ordering.isEmpty()) {
                continue;
            }
            int block = controlFlow.blockOf(i);
            int smallest = -1;
            for (int loop = 0; loop < loops.size(); loop++) {
                if (!retry[loop] && loops.get(loop).contains(block)
                        && (smallest == -1 || bodies[loop].length < bodies[smallest].length)) {
                    smallest = loop;
                }
            }
            if (smallest >= 0) {
                if (accessesByLoop[smallest] == null) {
                    accessesByLoop[smallest] = new BitSet();
                    loopOrder[loopsWithAccesses++] = smallest;
                }
                accessesByLoop[smallest].set(i);
                orderings[i] = ordering.get();
            }
        }

        List<FetchInLoop> findings = new ArrayList<>();
        for (int o = 0; o < loopsWithAccesses; o++) {
            int loop = loopOrder[o];
            int[] body = bodies[loop];
            BitSet loopAccesses = accessesByLoop[loop];
            long loopSamples = 0;
            for (int i : body) {
                loopSamples += samples[i];
            }
            if (total > 0 && loopSamples < minimumShare * total) {
                continue;
            }
            List<FetchInLoop.Access> accesses = new ArrayList<>();
            BitSet counted = new BitSet();
            for (int i = loopAccesses.nextSetBit(0); i >= 0; i = loopAccesses.nextSetBit(i + 1)) {
                int landing = orderings[i] == Ordering.ATOMIC_UPDATE ? UPDATE_LANDING_INSTRUCTIONS : 1;
                int end = Math.min(i + 1 + landing, controlFlow.blocks().get(controlFlow.blockOf(i)).end());
                long accessSamples = 0;
                for (int j = i; j < end; j++) {
                    accessSamples += samples[j];
                }
                accesses.add(new FetchInLoop.Access(code.get(i), orderings[i], accessSamples));
                counted.set(i, end);
            }
            long accessSamples = counted.stream().mapToLong(i -> samples[i]).sum();
            long header = code.get(controlFlow.blocks().get(loops.get(loop).header()).start()).address();
            findings.add(new FetchInLoop(header, java.util.Arrays.stream(body).mapToObj(code::get).toList(), loopSamples,
                    accesses, accessSamples));
        }
        findings.sort(Comparator.comparingLong(FetchInLoop::accessSamples).reversed()
                .thenComparing(Comparator.comparingLong(FetchInLoop::samples).reversed())
                .thenComparingLong(FetchInLoop::header));
        return findings;
    }
}
