package instructive.analyse;

import instructive.analyse.CardMarkModel.Add;
import instructive.analyse.CardMarkModel.CardCheck;
import instructive.analyse.CardMarkModel.CardIndex;
import instructive.analyse.CardMarkModel.Compare;
import instructive.analyse.CardMarkModel.Fence;
import instructive.analyse.CardMarkModel.Move;
import instructive.analyse.CardMarkModel.Operation;
import instructive.analyse.CardMarkModel.RegionShift;
import instructive.analyse.CardMarkModel.Xor;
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
 * Flags hot loops where G1's post-barrier has a large share of the samples: typically
 * stores of references to young objects into old ones, such as an array that survived a
 * collection filled with newly allocated objects. Such stores cross regions and their cards
 * aren't young, so each one passes the barrier's filters and pays for a StoreLoad fence and
 * a reload of the card, and dirties and queues the card when refinement has cleaned it.
 *
 * <p>The barrier is found by its shape (the {@link CardMarkModel} says which instructions
 * are which): a {@link Xor XOR} of a reference store's address with another register (the
 * new value), shifted right by the region size's logarithm ({@link RegionShift}, 20 to 29),
 * and a {@link CardIndex card index} of the same address whose card is loaded or compared
 * against a non-zero constant: G1's young card value (2 on JDK 25, 4 on JDK 17), where the
 * Serial and Parallel collectors' conditional card mark compares with 0. The barrier's
 * instructions are everything that uses the XOR's and the card index's results, through
 * registers, and the fences in their blocks. Its samples are only on what a store crossing
 * regions runs past the region filter (the card index and what uses it, and the fences:
 * the young check, the StoreLoad fence, the card's reload, store and queueing), and on the
 * instruction after each, where a stalled instruction's samples land. The region filter
 * itself runs for every reference store, and in a short loop takes its share of the
 * samples whatever is stored: on GitHub Actions runners, stores within a region put 12 to
 * 14% of their loop's samples on it and its neighbours.
 *
 * <p>Each barrier belongs to the smallest natural loop containing its reference store, or
 * to the cycle containing it if none does. A loop is reported if it has at least
 * {@code minimumShare} of the method's samples and its barriers, together, at least
 * {@code minimumBarrierShare} of the loop's; without samples, every loop with a barrier is.
 * The pre-barrier, which checks whether concurrent marking is active, isn't counted: it
 * costs the same for every reference store.
 *
 * <p>Findings come with the most samples on their barriers first.
 */
public final class G1PostBarrierRule {

    /** The default share of the method's samples a loop needs before it is reported. */
    public static final double DEFAULT_MINIMUM_SHARE = 0.1;
    /** The default share of the loop's samples its barriers need before it is reported. */
    public static final double DEFAULT_MINIMUM_BARRIER_SHARE = 0.05;

    private final CardMarkModel model;
    private final double minimumShare;
    private final double minimumBarrierShare;

    public G1PostBarrierRule(CardMarkModel model) {
        this(model, DEFAULT_MINIMUM_SHARE, DEFAULT_MINIMUM_BARRIER_SHARE);
    }

    public G1PostBarrierRule(CardMarkModel model, double minimumShare, double minimumBarrierShare) {
        if (!(minimumShare >= 0 && minimumShare <= 1)) {
            throw new IllegalArgumentException("minimum share not in [0, 1]: " + minimumShare);
        }
        if (!(minimumBarrierShare >= 0 && minimumBarrierShare <= 1)) {
            throw new IllegalArgumentException("minimum barrier share not in [0, 1]: " + minimumBarrierShare);
        }
        this.model = Objects.requireNonNull(model);
        this.minimumShare = minimumShare;
        this.minimumBarrierShare = minimumBarrierShare;
    }

    /** Every loop in {@code instructions} with a G1 post-barrier, ignoring samples. */
    public List<G1PostBarrierInLoop> apply(List<Instruction> instructions, RegisterModel registers) {
        return apply(instructions, registers, instruction -> 0);
    }

    /**
     * The hot loops in {@code instructions}, which must be in address order, whose G1
     * post-barriers have a large share of their samples.
     */
    public List<G1PostBarrierInLoop> apply(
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

        // Each barrier, found from its region check, in the smallest natural loop
        // containing it, or else the cycle.
        Map<Set<Integer>, List<Integer>> regionChecks = new LinkedHashMap<>();
        Map<Set<Integer>, Long> headers = new LinkedHashMap<>();
        Map<Set<Integer>, List<G1PostBarrierInLoop.Barrier>> byLoop = new LinkedHashMap<>();
        Map<Set<Integer>, Set<Integer>> barrierInstructions = new LinkedHashMap<>();
        for (int i = 0; i < code.size(); i++) {
            if (described.get(i).isEmpty() || !(described.get(i).get() instanceof RegionShift)) {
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
                Tracer tracer = new Tracer(controlFlow, graph, registers, described, regions.get(region));
                Set<Integer> members = new TreeSet<>();
                G1PostBarrierInLoop.Barrier barrier = tracer.barrier(i, samples, members);
                if (barrier != null) {
                    byLoop.computeIfAbsent(regions.get(region), r -> new ArrayList<>()).add(barrier);
                    barrierInstructions.computeIfAbsent(regions.get(region), r -> new TreeSet<>()).addAll(members);
                    headers.put(regions.get(region), regionHeaders.get(region));
                    break;
                }
            }
        }

        List<G1PostBarrierInLoop> findings = new ArrayList<>();
        for (Map.Entry<Set<Integer>, List<G1PostBarrierInLoop.Barrier>> entry : byLoop.entrySet()) {
            Set<Integer> body = entry.getKey();
            long loopSamples = body.stream().mapToLong(i -> samples[i]).sum();
            Set<Integer> counted = new HashSet<>();
            for (int i : barrierInstructions.get(body)) {
                counted.add(i);
                counted.add(i + 1);
            }
            long barrierSamples = counted.stream().filter(i -> i < samples.length).mapToLong(i -> samples[i]).sum();
            if (total > 0 && (loopSamples < minimumShare * total || barrierSamples < minimumBarrierShare * loopSamples)) {
                continue;
            }
            List<G1PostBarrierInLoop.Barrier> barriers = new ArrayList<>(entry.getValue());
            barriers.sort(Comparator.comparingLong(barrier -> barrier.referenceStore().address()));
            findings.add(new G1PostBarrierInLoop(headers.get(body), body.stream().map(code::get).toList(), loopSamples,
                    barrierSamples, barriers));
        }
        findings.sort(Comparator.comparingLong(G1PostBarrierInLoop::barrierSamples).reversed()
                .thenComparing(Comparator.comparingLong(G1PostBarrierInLoop::samples).reversed())
                .thenComparingLong(G1PostBarrierInLoop::header));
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
        final ControlFlowGraph controlFlow;
        final DependencyGraph graph;
        final RegisterModel registers;
        final List<Optional<Operation>> described;
        final Set<Integer> body;

        Tracer(ControlFlowGraph controlFlow, DependencyGraph graph, RegisterModel registers,
                List<Optional<Operation>> described, Set<Integer> body) {
            this.controlFlow = controlFlow;
            this.graph = graph;
            this.registers = registers;
            this.described = described;
            this.body = body;
        }

        // The barrier whose region check's shift is `shift`, or null if it isn't one. Its
        // instructions join `members`.
        G1PostBarrierInLoop.Barrier barrier(int shift, long[] samples, Set<Integer> members) {
            RegionShift region = (RegionShift) operation(shift);
            List<Integer> xors = roots(shift, List.of(region.source())).keySet().stream()
                    .filter(root -> operation(root) instanceof Xor).map(root -> (Integer) root).toList();
            if (xors.size() != 1) {
                return null;
            }
            int xor = xors.get(0);
            Set<Object> xored = roots(xor, ((Xor) operation(xor)).sources()).keySet();
            // The reference store whose address is one of the XOR's sources.
            int referenceStore = -1;
            for (int i : body) {
                Instruction instruction = graph.instruction(i);
                if (instruction.kind() != InstructionKind.STORE || operation(i) != null) {
                    continue;
                }
                RegisterUsage usage = registers.usage(instruction);
                List<String> address = new ArrayList<>(usage.reads());
                address.removeAll(usage.stored());
                if (usage.stored().isEmpty() || address.isEmpty()) {
                    continue;
                }
                Set<Object> stored = new HashSet<>(roots(i, address).keySet());
                stored.retainAll(xored);
                if (!stored.isEmpty() && (referenceStore < 0 || Math.abs(i - xor) < Math.abs(referenceStore - xor))) {
                    referenceStore = i;
                }
            }
            if (referenceStore < 0) {
                return null;
            }
            Set<Object> storeAddress = addressRoots(referenceStore);
            // The card index of the same address, and its young check: a load of the card
            // compared with a non-zero constant.
            int cardIndex = -1;
            int youngCheck = -1;
            for (int i : body) {
                if (!(operation(i) instanceof CardIndex index)) {
                    continue;
                }
                Set<Object> shifted = new HashSet<>(roots(i, List.of(index.source())).keySet());
                shifted.retainAll(storeAddress);
                if (shifted.isEmpty()) {
                    continue;
                }
                int check = youngCheck(i);
                if (check >= 0) {
                    cardIndex = i;
                    youngCheck = check;
                    break;
                }
            }
            if (cardIndex < 0) {
                return null;
            }
            // The region filter: the XOR, its shift and what uses them. Every reference store
            // runs it, whatever it stores.
            Set<Integer> filter = new TreeSet<>(List.of(xor, shift));
            users(xor, filter);
            // What a store crossing regions runs past it: everything using the card index's
            // result, and the fences in their blocks.
            Set<Integer> crossing = new TreeSet<>(List.of(cardIndex));
            users(cardIndex, crossing);
            Set<Integer> blocks = new HashSet<>();
            for (int i : crossing) {
                blocks.add(controlFlow.blockOf(i));
            }
            for (int i : body) {
                if (operation(i) instanceof Fence && blocks.contains(controlFlow.blockOf(i))) {
                    crossing.add(i);
                }
            }
            crossing.removeAll(filter);
            Set<Integer> instructions = new TreeSet<>(filter);
            instructions.addAll(crossing);
            members.addAll(crossing);
            Set<Integer> counted = new HashSet<>();
            for (int i : crossing) {
                counted.add(i);
                counted.add(i + 1);
            }
            long barrierSamples = counted.stream().filter(i -> i < samples.length).mapToLong(i -> samples[i]).sum();
            return new G1PostBarrierInLoop.Barrier(graph.instruction(referenceStore), graph.instruction(xor),
                    graph.instruction(shift), graph.instruction(cardIndex), graph.instruction(youngCheck),
                    instructions.stream().map(graph::instruction).toList(), barrierSamples);
        }

        // The load or compare of the card that card index `index` addresses against a
        // non-zero constant, or -1.
        private int youngCheck(int index) {
            for (int i : body) {
                if (!(operation(i) instanceof CardCheck check) || !roots(i, check.address()).containsKey(index)) {
                    continue;
                }
                if (check.comparedWith().isPresent()) {
                    if (check.comparedWith().getAsLong() != 0) {
                        return i;
                    }
                    continue;
                }
                for (int j : body) {
                    if (operation(j) instanceof Compare compare && compare.value() != 0
                            && roots(j, List.of(compare.register())).containsKey(i)) {
                        return i;
                    }
                }
            }
            return -1;
        }

        // The roots of a store's address registers.
        private Set<Object> addressRoots(int store) {
            RegisterUsage usage = registers.usage(graph.instruction(store));
            List<String> address = new ArrayList<>(usage.reads());
            address.removeAll(usage.stored());
            return roots(store, address).keySet();
        }

        // Adds to `users` every instruction in the body reading, within the iteration, a
        // value computed from instruction `from`, transitively.
        private void users(int from, Set<Integer> users) {
            List<Integer> work = new ArrayList<>(List.of(from));
            Set<Integer> seen = new HashSet<>(work);
            while (!work.isEmpty()) {
                int writer = work.remove(work.size() - 1);
                for (int i : body) {
                    if (seen.contains(i)) {
                        continue;
                    }
                    for (int dependency : graph.dependencies(i)) {
                        if (dependency == writer) {
                            seen.add(i);
                            users.add(i);
                            work.add(i);
                            break;
                        }
                    }
                }
            }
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
