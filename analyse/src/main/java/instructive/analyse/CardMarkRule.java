package instructive.analyse;

import instructive.analyse.CardMarkModel.Add;
import instructive.analyse.CardMarkModel.CardCheck;
import instructive.analyse.CardMarkModel.CardIndex;
import instructive.analyse.CardMarkModel.CardStore;
import instructive.analyse.CardMarkModel.Compare;
import instructive.analyse.CardMarkModel.Move;
import instructive.analyse.CardMarkModel.Operation;
import instructive.parse.Instruction;
import instructive.parse.InstructionKind;
import instructive.parse.RegisterModel;
import instructive.parse.RegisterUsage;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.ToLongFunction;

/**
 * Flags hot loops containing the Serial and Parallel collectors' card-marking store
 * barrier: after each reference store, a zero byte stored to the card table at the
 * store's address shifted right by the card shift, plus the table's base. G1, ZGC and
 * Shenandoah barriers aren't recognised.
 *
 * <p>A card mark is a byte store of zero (the {@link CardMarkModel} says which
 * instructions are which) whose address comes, through adds and moves, from a
 * {@link CardIndex card index}: a right shift by 7 to 10. The value shifted has to be the
 * address of a reference store in the loop, traced the same way, so the barrier is tied to
 * the store it follows. With {@code -XX:+UseCondCardMark} the card is loaded and checked
 * first; a byte load from the same card makes the mark {@link CardMarkInLoop.CardMark#conditional()
 * conditional}; G1's post-barrier, which compares the card with its young value (2) and
 * dirties it on a slow path, isn't reported. Values are traced within the loop, across its back edge too, accepting
 * the candidate definition of the needed shape where the control flow graph's uncommon
 * trap edges add others.
 *
 * <p>Each card mark belongs to the smallest natural loop containing it, or to the cycle
 * containing it if none does, and a loop is reported if it has at least
 * {@code minimumShare} of the method's samples, or always without samples. Each mark has
 * the samples on its instructions and on the instruction after each. They show what an
 * uncontended barrier costs, not a contended one: when threads share a line of the card
 * table, each card store waits in the store buffer for the line, and the stall is sampled
 * further on. In Docker on an Apple M2 (Linux AArch64), four threads storing into slices
 * of an array 1 KiB apart took 11 ns a store against 1.6 ns 128 KiB apart, while the card
 * stores' share of the samples fell from about 20% to 3%, the rest landing on the loads
 * and compares at the top of the next iteration. So the samples locate the loop, and the
 * barrier in it explains them only as a candidate. How much sharing costs depends on the
 * machine: macOS on the same cores and GitHub Actions runners didn't slow down with two
 * threads at all.
 *
 * <p>Findings come hottest loop first, then by the samples on their barriers.
 */
public final class CardMarkRule {

    /** The default share of the method's samples a loop needs before it is reported. */
    public static final double DEFAULT_MINIMUM_SHARE = 0.1;

    private final CardMarkModel model;
    private final double minimumShare;

    public CardMarkRule(CardMarkModel model) {
        this(model, DEFAULT_MINIMUM_SHARE);
    }

    public CardMarkRule(CardMarkModel model, double minimumShare) {
        if (!(minimumShare >= 0 && minimumShare <= 1)) {
            throw new IllegalArgumentException("minimum share not in [0, 1]: " + minimumShare);
        }
        this.model = Objects.requireNonNull(model);
        this.minimumShare = minimumShare;
    }

    /** Every loop in {@code instructions} with card marks, ignoring samples. */
    public List<CardMarkInLoop> apply(List<Instruction> instructions, RegisterModel registers) {
        return apply(instructions, registers, instruction -> 0);
    }

    /** The hot loops in {@code instructions}, which must be in address order, with card marks. */
    public List<CardMarkInLoop> apply(
            List<Instruction> instructions, RegisterModel registers, ToLongFunction<Instruction> sampleCount) {
        ControlFlowGraph controlFlow = ControlFlowGraph.of(instructions);
        DependencyGraph graph = DependencyGraph.of(controlFlow, registers);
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
        List<Set<Integer>> bodies = new ArrayList<>();
        for (ControlFlowGraph.Loop loop : loops) {
            Set<Integer> body = new TreeSet<>();
            BitSet blocks = loop.blocks();
            for (int block = blocks.nextSetBit(0); block >= 0; block = blocks.nextSetBit(block + 1)) {
                ControlFlowGraph.BasicBlock basicBlock = controlFlow.blocks().get(block);
                for (int i = basicBlock.start(); i < basicBlock.end(); i++) {
                    body.add(i);
                }
            }
            bodies.add(body);
        }
        List<Set<Integer>> cycles = Cycles.of(controlFlow);

        // Each card mark in the smallest natural loop containing it, or else the cycle.
        Map<Set<Integer>, List<CardMarkInLoop.CardMark>> byLoop = new LinkedHashMap<>();
        Map<Set<Integer>, Long> headers = new LinkedHashMap<>();
        for (int i = 0; i < code.size(); i++) {
            if (described.get(i).isEmpty() || !(described.get(i).get() instanceof CardStore)) {
                continue;
            }
            List<Set<Integer>> regions = new ArrayList<>();
            List<Long> regionHeaders = new ArrayList<>();
            int loop = smallestLoop(controlFlow, bodies, i);
            if (loop >= 0) {
                regions.add(bodies.get(loop));
                regionHeaders.add(code.get(controlFlow.blocks().get(loops.get(loop).header()).start()).address());
            }
            for (Set<Integer> cycle : cycles) {
                if (cycle.contains(i) && (loop < 0 || !cycle.equals(bodies.get(loop)))) {
                    regions.add(cycle);
                    regionHeaders.add(Cycles.entry(controlFlow, cycle));
                }
            }
            for (int region = 0; region < regions.size(); region++) {
                CardMarkInLoop.CardMark mark = new Tracer(graph, registers, described, regions.get(region)).mark(i, samples);
                if (mark != null) {
                    byLoop.computeIfAbsent(regions.get(region), r -> new ArrayList<>()).add(mark);
                    headers.put(regions.get(region), regionHeaders.get(region));
                    break;
                }
            }
        }

        List<CardMarkInLoop> findings = new ArrayList<>();
        for (Map.Entry<Set<Integer>, List<CardMarkInLoop.CardMark>> entry : byLoop.entrySet()) {
            Set<Integer> body = entry.getKey();
            long loopSamples = body.stream().mapToLong(i -> samples[i]).sum();
            if (total > 0 && loopSamples < minimumShare * total) {
                continue;
            }
            findings.add(new CardMarkInLoop(headers.get(body), body.stream().map(code::get).toList(), loopSamples,
                    entry.getValue()));
        }
        findings.sort(Comparator.comparingLong(CardMarkInLoop::samples).reversed()
                .thenComparing(Comparator.comparingLong(CardMarkInLoop::barrierSamples).reversed())
                .thenComparingLong(CardMarkInLoop::header));
        return findings;
    }

    // The smallest loop containing instruction `i`, or -1.
    private static int smallestLoop(ControlFlowGraph controlFlow, List<Set<Integer>> bodies, int i) {
        int smallest = -1;
        for (int loop = 0; loop < bodies.size(); loop++) {
            if (controlFlow.loops().get(loop).contains(controlFlow.blockOf(i))
                    && (smallest == -1 || bodies.get(loop).size() < bodies.get(smallest).size())) {
                smallest = loop;
            }
        }
        return smallest;
    }

    // A register the loop doesn't write, standing for its value as a root.
    private record Invariant(String register) {}

    // Traces values within one loop's body, through adds and moves.
    private static final class Tracer {
        final DependencyGraph graph;
        final RegisterModel registers;
        final List<Optional<Operation>> described;
        final Set<Integer> body;

        Tracer(DependencyGraph graph, RegisterModel registers, List<Optional<Operation>> described, Set<Integer> body) {
            this.graph = graph;
            this.registers = registers;
            this.described = described;
            this.body = body;
        }

        // The card mark whose card store is `dirty`, or null if it isn't one.
        CardMarkInLoop.CardMark mark(int dirty, long[] samples) {
            CardStore store = (CardStore) operation(dirty);
            // The card's address: the table's base plus the card index.
            Map<Object, Set<Integer>> address = roots(dirty, store.address());
            List<Integer> indexes = address.keySet().stream().filter(root -> operation(root) instanceof CardIndex)
                    .map(root -> (Integer) root).toList();
            if (indexes.size() != 1) {
                return null;
            }
            int index = indexes.get(0);
            Set<Integer> barrier = new TreeSet<>(address.get(index));
            barrier.add(index);
            barrier.add(dirty);
            // The reference store the barrier follows: its address and the shifted value
            // come from the same instructions.
            Set<Object> shifted = roots(index, List.of(((CardIndex) operation(index)).source())).keySet();
            int referenceStore = -1;
            for (int i : body) {
                Instruction instruction = graph.instruction(i);
                if (i == dirty || instruction.kind() != InstructionKind.STORE || operation(i) instanceof CardStore) {
                    continue;
                }
                RegisterUsage usage = registers.usage(instruction);
                List<String> base = new ArrayList<>(usage.reads());
                base.removeAll(usage.stored());
                if (usage.stored().isEmpty() || base.isEmpty()) {
                    continue;
                }
                Set<Object> stored = new HashSet<>(roots(i, base).keySet());
                stored.retainAll(shifted);
                if (!stored.isEmpty() && (referenceStore < 0 || distance(i, index) < distance(referenceStore, index))) {
                    referenceStore = i;
                }
            }
            if (referenceStore < 0) {
                return null;
            }
            // With -XX:+UseCondCardMark, a load of the same card, compared with 0 (dirty).
            // G1 compares it with 2 (young) and dirties it on a slow path: not this barrier.
            int check = -1;
            for (int i : body) {
                if (operation(i) instanceof CardCheck load && roots(i, load.address()).containsKey(index)) {
                    if (load.comparedWith().isPresent() && load.comparedWith().getAsLong() != 0) {
                        return null;
                    }
                    for (int j : body) {
                        if (operation(j) instanceof Compare compare && compare.value() != 0
                                && roots(j, List.of(compare.register())).containsKey(i)) {
                            return null;
                        }
                    }
                    check = i;
                    barrier.add(i);
                    break;
                }
            }
            Set<Integer> counted = new HashSet<>();
            for (int i : barrier) {
                counted.add(i);
                counted.add(i + 1);
            }
            long barrierSamples = counted.stream().filter(i -> i < samples.length).mapToLong(i -> samples[i]).sum();
            return new CardMarkInLoop.CardMark(graph.instruction(referenceStore), graph.instruction(index),
                    check < 0 ? Optional.empty() : Optional.of(graph.instruction(check)), graph.instruction(dirty),
                    barrier.stream().map(graph::instruction).toList(), barrierSamples);
        }

        // How far apart two instructions are, in instructions.
        private static int distance(int a, int b) {
            return Math.abs(a - b);
        }

        // The instructions in the body that may compute the values of `registers` at
        // `user`, through adds and moves, each with the adds and moves on the way.
        private Map<Object, Set<Integer>> roots(int user, List<String> registers) {
            Map<Object, Set<Integer>> roots = new LinkedHashMap<>();
            for (String register : registers) {
                roots(user, register, new TreeSet<>(), roots, 0);
            }
            return roots;
        }

        private void roots(int user, String register, Set<Integer> path, Map<Object, Set<Integer>> roots, int depth) {
            if (depth > 8) {
                return;
            }
            Set<Integer> writers = writers(user, register);
            if (writers.isEmpty()) {
                // Not written in the loop: the register itself, such as an object the loop
                // stores into, is the value's source.
                roots.putIfAbsent(new Invariant(register), path);
            }
            for (int writer : writers) {
                Operation operation = operation(writer);
                if (path.contains(writer)) {
                    continue;
                }
                Set<Integer> next = new TreeSet<>(path);
                next.add(writer);
                if (operation instanceof Move move) {
                    roots(writer, move.source(), next, roots, depth + 1);
                } else if (operation instanceof Add add) {
                    roots.putIfAbsent(writer, path);
                    for (String source : add.sources()) {
                        roots(writer, source, next, roots, depth + 1);
                    }
                } else {
                    roots.putIfAbsent(writer, path);
                }
            }
        }

        // The instructions in the body writing `register` that reach `user`.
        private Set<Integer> writers(int user, String register) {
            Set<Integer> writers = new TreeSet<>();
            for (int[] candidates : new int[][] {graph.dependencies(user), graph.loopCarriedDependencies(user)}) {
                for (int writer : candidates) {
                    if (body.contains(writer) && registers.usage(graph.instruction(writer)).writes().contains(register)) {
                        writers.add(writer);
                    }
                }
            }
            return writers;
        }

        private Operation operation(int i) {
            return described.get(i).orElse(null);
        }

        // An instruction's operation, or null if `root` is an invariant register.
        private Operation operation(Object root) {
            return root instanceof Integer i ? operation(i.intValue()) : null;
        }
    }
}
