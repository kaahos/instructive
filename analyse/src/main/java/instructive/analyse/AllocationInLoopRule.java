package instructive.analyse;

import instructive.analyse.AllocationModel.Bump;
import instructive.analyse.AllocationModel.Compare;
import instructive.analyse.AllocationModel.Move;
import instructive.analyse.AllocationModel.Operation;
import instructive.analyse.AllocationModel.ThreadLoad;
import instructive.analyse.AllocationModel.ThreadStore;
import instructive.disassemble.Instruction;
import instructive.disassemble.InstructionKind;
import instructive.disassemble.RegisterModel;
import instructive.disassemble.RegisterUsage;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.ToLongFunction;

/**
 * Flags hot loops that allocate: loops containing C2's inline TLAB allocation, which is
 * what autoboxing, and objects and arrays created per element, compile to when escape
 * analysis doesn't remove them.
 *
 * <p>An allocation is found from the store of the TLAB's new top: a store to a field of
 * the current thread (the {@link AllocationModel} says which instructions access the
 * thread) whose value is a {@link Bump bump} of a load of the same field, through any
 * moves, compared with another field of the thread (the TLAB's end). Offsets aren't
 * assumed, since they differ between JDKs; requiring the compare with another thread
 * field leaves out other thread-local counters, such as the index of G1's barrier queues,
 * which are loaded, changed and stored back too. Values are traced within the loop,
 * across its back edge as well, since C2 rotates loops and the store can come first. The
 * stores whose address is the new object (its header, class and fields) are its
 * initialisation.
 *
 * <p>Each allocation belongs to the smallest natural loop containing it. If none does,
 * it belongs to the cycle containing it: a loop entered at more than one place, as when
 * C2 enters a rotated loop in its middle and the control flow graph also lets an
 * uncommon trap's call fall through into it (calls are assumed to return). Its header is
 * then its first block entered from outside. A loop is reported if it has at least
 * {@code minimumShare} of the method's samples, or always without samples. An allocation on a path the loop rarely takes is reported too; its
 * samples, on its fast path and initialisation and the instruction after each, show how
 * hot it is. The cost the samples miss is the garbage collector's, which runs elsewhere.
 *
 * <p>Findings come with the most samples on their allocations first, then the hottest loops.
 */
public final class AllocationInLoopRule {

    /** The default share of the method's samples a loop needs before it is reported. */
    public static final double DEFAULT_MINIMUM_SHARE = 0.1;

    private final AllocationModel model;
    private final double minimumShare;

    public AllocationInLoopRule(AllocationModel model) {
        this(model, DEFAULT_MINIMUM_SHARE);
    }

    public AllocationInLoopRule(AllocationModel model, double minimumShare) {
        if (!(minimumShare >= 0 && minimumShare <= 1)) {
            throw new IllegalArgumentException("minimum share not in [0, 1]: " + minimumShare);
        }
        this.model = Objects.requireNonNull(model);
        this.minimumShare = minimumShare;
    }

    /** Every loop in {@code instructions} that allocates, ignoring samples. */
    public List<AllocationInLoop> apply(List<Instruction> instructions, RegisterModel registers) {
        return apply(instructions, registers, instruction -> 0);
    }

    /** The hot loops in {@code instructions}, which must be in address order, that allocate. */
    public List<AllocationInLoop> apply(
            List<Instruction> instructions, RegisterModel registers, ToLongFunction<Instruction> sampleCount) {
        return apply(MethodGraphs.of(instructions, registers), sampleCount);
    }

    /** As {@link #apply(List, RegisterModel, ToLongFunction)}, on graphs shared with other rules. */
    public List<AllocationInLoop> apply(MethodGraphs graphs, ToLongFunction<Instruction> sampleCount) {
        List<Instruction> instructions = graphs.code();
        ControlFlowGraph controlFlow = graphs.controlFlow();
        DependencyGraph graph = graphs.dependencies();
        List<Instruction> code = controlFlow.instructions();
        long[] samples = new long[code.size()];
        long total = 0;
        List<Optional<Operation>> described = new ArrayList<>();
        for (int i = 0; i < code.size(); i++) {
            samples[i] = sampleCount.applyAsLong(code.get(i));
            total += samples[i];
            described.add(model.describe(code.get(i)));
        }
        List<ControlFlowGraph.Loop> loops = controlFlow.loops();
        List<BitSet> bodies = graphs.loopBodies();

        // Cycles that aren't natural loops: entered at more than one place, which happens
        // when the control flow graph lets an uncommon trap's call fall through into a loop.
        List<BitSet> cycles = graphs.cycles();

        // Each allocation in the smallest natural loop containing it, or else the cycle.
        Map<BitSet, List<AllocationInLoop.Allocation>> byLoop = new LinkedHashMap<>();
        // One tracer per region, so its traced roots serve every thread store in it.
        Map<BitSet, Tracer> tracers = new IdentityHashMap<>();
        Map<BitSet, Long> headers = new LinkedHashMap<>();
        for (int i = 0; i < code.size(); i++) {
            if (described.get(i).isEmpty() || !(described.get(i).get() instanceof ThreadStore)) {
                continue;
            }
            List<BitSet> regions = new ArrayList<>();
            List<Long> regionHeaders = new ArrayList<>();
            int loop = smallestLoop(controlFlow, bodies, i);
            if (loop >= 0) {
                regions.add(bodies.get(loop));
                regionHeaders.add(code.get(controlFlow.blocks().get(loops.get(loop).header()).start()).address());
            }
            for (BitSet cycle : cycles) {
                if (cycle.get(i) && (loop < 0 || !cycle.equals(bodies.get(loop)))) {
                    regions.add(cycle);
                    regionHeaders.add(Cycles.entry(controlFlow, cycle));
                }
            }
            for (int region = 0; region < regions.size(); region++) {
                Tracer tracer = tracers.computeIfAbsent(regions.get(region), body -> new Tracer(graph, described, body));
                AllocationInLoop.Allocation allocation = tracer.allocation(i, samples);
                if (allocation != null) {
                    byLoop.computeIfAbsent(regions.get(region), l -> new ArrayList<>()).add(allocation);
                    headers.put(regions.get(region), regionHeaders.get(region));
                    break;
                }
            }
        }

        List<AllocationInLoop> findings = new ArrayList<>();
        for (Map.Entry<BitSet, List<AllocationInLoop.Allocation>> entry : byLoop.entrySet()) {
            BitSet body = entry.getKey();
            long loopSamples = body.stream().mapToLong(i -> samples[i]).sum();
            if (total > 0 && loopSamples < minimumShare * total) {
                continue;
            }
            long header = headers.get(body);
            List<AllocationInLoop.Allocation> allocations = new ArrayList<>(entry.getValue());
            allocations.sort(Comparator.comparingLong(allocation -> allocation.bump().address()));
            findings.add(new AllocationInLoop(header, body.stream().mapToObj(code::get).toList(), loopSamples, allocations));
        }
        findings.sort(Comparator.comparingLong(AllocationInLoop::allocationSamples).reversed()
                .thenComparing(Comparator.comparingLong(AllocationInLoop::samples).reversed())
                .thenComparingLong(AllocationInLoop::header));
        return findings;
    }

    // The smallest loop containing instruction `i`, or -1.
    private static int smallestLoop(ControlFlowGraph controlFlow, List<BitSet> bodies, int i) {
        int smallest = -1;
        for (int loop = 0; loop < bodies.size(); loop++) {
            if (controlFlow.loops().get(loop).contains(controlFlow.blockOf(i))
                    && (smallest == -1 || bodies.get(loop).cardinality() < bodies.get(smallest).cardinality())) {
                smallest = loop;
            }
        }
        return smallest;
    }

    // Traces values within one loop's body, through moves.
    private static final class Tracer {
        final DependencyGraph graph;
        final List<Optional<Operation>> described;
        final BitSet body;
        // roots(user, register), by user then register: the walk starts afresh at each, so
        // its result depends on nothing else.
        final RegisterCache<Roots> cache = new RegisterCache<>();

        Tracer(DependencyGraph graph, List<Optional<Operation>> described, BitSet body) {
            this.graph = graph;
            this.described = described;
            this.body = body;
        }

        // The allocation whose new top `store` stores, or null if it isn't one.
        AllocationInLoop.Allocation allocation(int store, long[] samples) {
            ThreadStore top = (ThreadStore) described.get(store).get();
            BitSet fastPath = new BitSet();
            fastPath.set(store);
            // The stored value is a bump of the TLAB's top.
            Roots stored = roots(store, top.source());
            int bump = -1;
            for (int k = 0; k < stored.size(); k++) {
                if (operation(stored.root(k)) instanceof Bump) {
                    if (bump >= 0) {
                        return null;
                    }
                    bump = stored.root(k);
                }
            }
            if (bump < 0) {
                return null;
            }
            Bump add = (Bump) operation(bump);
            fastPath.set(bump);
            fastPath.or(stored.moves(bump));
            // One of the bump's sources is the TLAB's top, loaded from the same field.
            int load = -1;
            for (String source : add.sources()) {
                Roots roots = roots(bump, source);
                int only = -1;
                int found = 0;
                for (int k = 0; k < roots.size(); k++) {
                    if (operation(roots.root(k)) instanceof ThreadLoad field && field.offset() == top.offset()) {
                        only = roots.root(k);
                        found++;
                    }
                }
                if (found == 1) {
                    load = only;
                    fastPath.or(roots.moves(load));
                    break;
                }
            }
            if (load < 0) {
                return null;
            }
            fastPath.set(load);
            // The new top is compared with another field of the thread: the TLAB's end.
            if (!compared(bump, top.offset(), fastPath)) {
                return null;
            }
            // The stores addressed by the new object: its initialisation.
            BitSet initialisation = new BitSet();
            for (int i = body.nextSetBit(0); i >= 0; i = body.nextSetBit(i + 1)) {
                if (i == store || graph.instruction(i).kind() != InstructionKind.STORE) {
                    continue;
                }
                RegisterUsage usage = graph.usage(i);
                // Its address registers: what it reads but doesn't store.
                for (String register : usage.reads()) {
                    if (!usage.stored().contains(register) && roots(i, register).contains(load)) {
                        initialisation.set(i);
                        break;
                    }
                }
            }
            BitSet counted = new BitSet();
            for (int i = fastPath.nextSetBit(0); i >= 0; i = fastPath.nextSetBit(i + 1)) {
                counted.set(i, i + 2);
            }
            for (int i = initialisation.nextSetBit(0); i >= 0; i = initialisation.nextSetBit(i + 1)) {
                counted.set(i, i + 2);
            }
            long allocationSamples = counted.stream().filter(i -> i < samples.length).mapToLong(i -> samples[i]).sum();
            return new AllocationInLoop.Allocation(graph.instruction(store), graph.instruction(bump),
                    fastPath.stream().mapToObj(graph::instruction).toList(), initialisation.stream().mapToObj(graph::instruction).toList(),
                    add.size(), allocationSamples);
        }

        // Whether a compare in the loop reads the bumped value and another thread field,
        // in memory or loaded into a register. The compare and that load join `fastPath`.
        private boolean compared(int bump, long topOffset, BitSet fastPath) {
            for (int i = body.nextSetBit(0); i >= 0; i = body.nextSetBit(i + 1)) {
                if (!(operation(i) instanceof Compare compare)) {
                    continue;
                }
                boolean readsBump = false;
                int end = -1;
                for (String register : compare.registers()) {
                    Roots roots = roots(i, register);
                    if (roots.contains(bump)) {
                        readsBump = true;
                    }
                    for (int k = 0; k < roots.size(); k++) {
                        int root = roots.root(k);
                        if (operation(root) instanceof ThreadLoad field && field.offset() != topOffset) {
                            end = root;
                        }
                    }
                }
                OptionalLong field = compare.threadField();
                if (readsBump && (end >= 0 || (field.isPresent() && field.getAsLong() != topOffset))) {
                    fastPath.set(i);
                    if (end >= 0) {
                        fastPath.set(end);
                    }
                    return true;
                }
            }
            return false;
        }

        // The instructions in the body that may compute `register`'s value at `user`, in
        // this iteration or from the one before, each with the moves on the way. More than
        // one can reach where the control flow graph lets an uncommon trap's call fall
        // through; the callers pick the one with the shape they need.
        private Roots roots(int user, String register) {
            return cache.get(user, register, r -> {
                Roots roots = new Roots();
                roots(user, r, new BitSet(), roots, 0);
                return roots;
            });
        }

        private void roots(int user, String register, BitSet moves, Roots roots, int depth) {
            if (depth > 8) {
                return;
            }
            for (int writer : graph.writersIn(user, register, body)) {
                if (operation(writer) instanceof Move move && !moves.get(writer)) {
                    // One path, extended and restored: copied only when a root is recorded.
                    moves.set(writer);
                    roots(writer, move.source(), moves, roots, depth + 1);
                    moves.clear(writer);
                } else {
                    roots.addIfAbsent(writer, moves);
                }
            }
        }

        private Operation operation(int i) {
            return described.get(i).orElse(null);
        }
    }

    // The roots a value may come from, in the order found, each with the moves on the way
    // to it (a handful: searched in order). Not changed once cached.
    private static final class Roots {
        private int[] roots = new int[2];
        private BitSet[] moves = new BitSet[2];
        private int size;

        int size() {
            return size;
        }

        int root(int k) {
            return roots[k];
        }

        boolean contains(int root) {
            return indexOf(root) >= 0;
        }

        // The moves on the way to a root it contains.
        BitSet moves(int root) {
            return moves[indexOf(root)];
        }

        // Records a root, with a copy of the moves, unless already there.
        void addIfAbsent(int root, BitSet path) {
            if (contains(root)) {
                return;
            }
            if (size == roots.length) {
                roots = java.util.Arrays.copyOf(roots, size * 2);
                moves = java.util.Arrays.copyOf(moves, size * 2);
            }
            roots[size] = root;
            moves[size++] = (BitSet) path.clone();
        }

        private int indexOf(int root) {
            for (int k = 0; k < size; k++) {
                if (roots[k] == root) {
                    return k;
                }
            }
            return -1;
        }
    }
}
