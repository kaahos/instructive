package instructive.analyse;

import instructive.analyse.AllocationModel.Bump;
import instructive.analyse.AllocationModel.Compare;
import instructive.analyse.AllocationModel.Move;
import instructive.analyse.AllocationModel.Operation;
import instructive.analyse.AllocationModel.ThreadLoad;
import instructive.analyse.AllocationModel.ThreadStore;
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
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeSet;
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

        // Cycles that aren't natural loops: entered at more than one place, which happens
        // when the control flow graph lets an uncommon trap's call fall through into a loop.
        List<Set<Integer>> cycles = cycles(controlFlow);

        // Each allocation in the smallest natural loop containing it, or else the cycle.
        Map<Set<Integer>, List<AllocationInLoop.Allocation>> byLoop = new LinkedHashMap<>();
        Map<Set<Integer>, Long> headers = new LinkedHashMap<>();
        for (int i = 0; i < code.size(); i++) {
            if (described.get(i).isEmpty() || !(described.get(i).get() instanceof ThreadStore)) {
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
                    regionHeaders.add(entry(controlFlow, cycle));
                }
            }
            for (int region = 0; region < regions.size(); region++) {
                Tracer tracer = new Tracer(graph, registers, described, regions.get(region));
                AllocationInLoop.Allocation allocation = tracer.allocation(i, samples);
                if (allocation != null) {
                    byLoop.computeIfAbsent(regions.get(region), l -> new ArrayList<>()).add(allocation);
                    headers.put(regions.get(region), regionHeaders.get(region));
                    break;
                }
            }
        }

        List<AllocationInLoop> findings = new ArrayList<>();
        for (Map.Entry<Set<Integer>, List<AllocationInLoop.Allocation>> entry : byLoop.entrySet()) {
            Set<Integer> body = entry.getKey();
            long loopSamples = body.stream().mapToLong(i -> samples[i]).sum();
            if (total > 0 && loopSamples < minimumShare * total) {
                continue;
            }
            long header = headers.get(body);
            List<AllocationInLoop.Allocation> allocations = new ArrayList<>(entry.getValue());
            allocations.sort(Comparator.comparingLong(allocation -> allocation.bump().address()));
            findings.add(new AllocationInLoop(header, body.stream().map(code::get).toList(), loopSamples, allocations));
        }
        findings.sort(Comparator.comparingLong(AllocationInLoop::allocationSamples).reversed()
                .thenComparing(Comparator.comparingLong(AllocationInLoop::samples).reversed())
                .thenComparingLong(AllocationInLoop::header));
        return findings;
    }

    // The control flow graph's strongly connected components with a cycle, as sets of
    // instruction indexes (Tarjan's algorithm, iteratively).
    private static List<Set<Integer>> cycles(ControlFlowGraph controlFlow) {
        List<ControlFlowGraph.BasicBlock> blocks = controlFlow.blocks();
        int n = blocks.size();
        int[] index = new int[n];
        int[] low = new int[n];
        boolean[] onStack = new boolean[n];
        java.util.Arrays.fill(index, -1);
        java.util.ArrayDeque<Integer> stack = new java.util.ArrayDeque<>();
        List<Set<Integer>> cycles = new ArrayList<>();
        int counter = 0;
        for (int root = 0; root < n; root++) {
            if (index[root] >= 0) {
                continue;
            }
            java.util.ArrayDeque<int[]> work = new java.util.ArrayDeque<>();
            work.push(new int[] {root, 0});
            index[root] = low[root] = counter++;
            stack.push(root);
            onStack[root] = true;
            while (!work.isEmpty()) {
                int[] frame = work.peek();
                int block = frame[0];
                List<Integer> successors = blocks.get(block).successors();
                if (frame[1] < successors.size()) {
                    int successor = successors.get(frame[1]++);
                    if (index[successor] < 0) {
                        index[successor] = low[successor] = counter++;
                        stack.push(successor);
                        onStack[successor] = true;
                        work.push(new int[] {successor, 0});
                    } else if (onStack[successor]) {
                        low[block] = Math.min(low[block], index[successor]);
                    }
                    continue;
                }
                work.pop();
                if (!work.isEmpty()) {
                    int parent = work.peek()[0];
                    low[parent] = Math.min(low[parent], low[block]);
                }
                if (low[block] == index[block]) {
                    List<Integer> component = new ArrayList<>();
                    int member;
                    do {
                        member = stack.pop();
                        onStack[member] = false;
                        component.add(member);
                    } while (member != block);
                    boolean cyclic = component.size() > 1 || blocks.get(block).successors().contains(block);
                    if (cyclic) {
                        Set<Integer> instructions = new TreeSet<>();
                        for (int b : component) {
                            for (int i = blocks.get(b).start(); i < blocks.get(b).end(); i++) {
                                instructions.add(i);
                            }
                        }
                        cycles.add(instructions);
                    }
                }
            }
        }
        return cycles;
    }

    // The address of a cycle's entry: its first block, by address, entered from outside it.
    private static long entry(ControlFlowGraph controlFlow, Set<Integer> cycle) {
        for (int i : cycle) {
            ControlFlowGraph.BasicBlock block = controlFlow.blocks().get(controlFlow.blockOf(i));
            if (block.start() == i && block.predecessors().stream()
                    .anyMatch(predecessor -> !cycle.contains(controlFlow.blocks().get(predecessor).start()))) {
                return controlFlow.instructions().get(i).address();
            }
        }
        return controlFlow.instructions().get(cycle.iterator().next()).address();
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

    // Traces values within one loop's body, through moves.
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

        // The allocation whose new top `store` stores, or null if it isn't one.
        AllocationInLoop.Allocation allocation(int store, long[] samples) {
            ThreadStore top = (ThreadStore) described.get(store).get();
            Set<Integer> fastPath = new TreeSet<>(List.of(store));
            // The stored value is a bump of the TLAB's top.
            Map<Integer, Set<Integer>> stored = roots(store, top.source());
            List<Integer> bumps = stored.keySet().stream().filter(root -> operation(root) instanceof Bump).toList();
            if (bumps.size() != 1) {
                return null;
            }
            int bump = bumps.get(0);
            Bump add = (Bump) operation(bump);
            fastPath.add(bump);
            fastPath.addAll(stored.get(bump));
            // One of the bump's sources is the TLAB's top, loaded from the same field.
            int load = -1;
            for (String source : add.sources()) {
                Map<Integer, Set<Integer>> roots = roots(bump, source);
                List<Integer> loads = roots.keySet().stream()
                        .filter(root -> operation(root) instanceof ThreadLoad field && field.offset() == top.offset())
                        .toList();
                if (loads.size() == 1) {
                    load = loads.get(0);
                    fastPath.addAll(roots.get(load));
                    break;
                }
            }
            if (load < 0) {
                return null;
            }
            fastPath.add(load);
            // The new top is compared with another field of the thread: the TLAB's end.
            if (!compared(bump, top.offset(), fastPath)) {
                return null;
            }
            // The stores addressed by the new object: its initialisation.
            Set<Integer> initialisation = new TreeSet<>();
            for (int i : body) {
                if (i == store || graph.instruction(i).kind() != InstructionKind.STORE) {
                    continue;
                }
                RegisterUsage usage = registers.usage(graph.instruction(i));
                Set<String> address = new HashSet<>(usage.reads());
                address.removeAll(usage.stored());
                for (String register : address) {
                    if (roots(i, register).containsKey(load)) {
                        initialisation.add(i);
                        break;
                    }
                }
            }
            Set<Integer> counted = new HashSet<>();
            for (int i : fastPath) {
                counted.add(i);
                counted.add(i + 1);
            }
            for (int i : initialisation) {
                counted.add(i);
                counted.add(i + 1);
            }
            long allocationSamples = counted.stream().filter(i -> i < samples.length).mapToLong(i -> samples[i]).sum();
            return new AllocationInLoop.Allocation(graph.instruction(store), graph.instruction(bump),
                    fastPath.stream().map(graph::instruction).toList(), initialisation.stream().map(graph::instruction).toList(),
                    add.size(), allocationSamples);
        }

        // Whether a compare in the loop reads the bumped value and another thread field,
        // in memory or loaded into a register. The compare and that load join `fastPath`.
        private boolean compared(int bump, long topOffset, Set<Integer> fastPath) {
            for (int i : body) {
                if (!(operation(i) instanceof Compare compare)) {
                    continue;
                }
                boolean readsBump = false;
                int end = -1;
                for (String register : compare.registers()) {
                    Map<Integer, Set<Integer>> roots = roots(i, register);
                    if (roots.containsKey(bump)) {
                        readsBump = true;
                    }
                    for (int root : roots.keySet()) {
                        if (operation(root) instanceof ThreadLoad field && field.offset() != topOffset) {
                            end = root;
                        }
                    }
                }
                OptionalLong field = compare.threadField();
                if (readsBump && (end >= 0 || (field.isPresent() && field.getAsLong() != topOffset))) {
                    fastPath.add(i);
                    if (end >= 0) {
                        fastPath.add(end);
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
        private Map<Integer, Set<Integer>> roots(int user, String register) {
            Map<Integer, Set<Integer>> roots = new LinkedHashMap<>();
            roots(user, register, new TreeSet<>(), roots, 0);
            return roots;
        }

        private void roots(int user, String register, Set<Integer> moves, Map<Integer, Set<Integer>> roots, int depth) {
            if (depth > 8) {
                return;
            }
            for (int writer : writers(user, register)) {
                if (operation(writer) instanceof Move move && !moves.contains(writer)) {
                    Set<Integer> path = new TreeSet<>(moves);
                    path.add(writer);
                    roots(writer, move.source(), path, roots, depth + 1);
                } else {
                    roots.putIfAbsent(writer, moves);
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
    }
}
