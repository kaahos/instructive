package instructive.analyse;

import instructive.disassemble.Instruction;
import instructive.disassemble.RegisterModel;
import instructive.disassemble.RegisterUsage;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Data dependencies between a method's instructions, following its control flow.
 *
 * <p>An instruction depends on every instruction whose write to a register it reads can
 * reach it along some path through the {@link ControlFlowGraph}: its reaching
 * definitions. Following dependencies back gives chains of instructions that must
 * complete one after another.
 *
 * <p>Dependencies come in two kinds. Reaching definitions are computed twice, once on
 * the whole graph and once without its retreating edges (loop back-edges). A write that
 * reaches an instruction only around a back-edge is <em>loop-carried</em>: the
 * instruction uses a value computed on a previous iteration. The rest are within one
 * pass through the code.
 *
 * <ul>
 *   <li><b>Straight-line chains</b> ({@link #chainLength(int)}) follow within-iteration
 *       dependencies between instructions in the same innermost loop (or both outside any
 *       loop), so a chain describes one iteration and doesn't run in from code before the
 *       loop or out into code after it.</li>
 *   <li><b>Recurrences</b> ({@link #recurrences()}) are cycles closed by a loop-carried
 *       dependency: the longest within-iteration path from the instruction using the
 *       carried value back to the instruction producing it, inside their loop. A
 *       recurrence's length is how many dependent instructions every iteration must run
 *       in sequence, however many iterations the loop is unrolled into.</li>
 * </ul>
 *
 * <p>An instruction whose register usage is unknown (one that couldn't be decoded) may
 * have written any register, so no definition reaches past it.
 *
 * <p>Built {@linkplain #of(ControlFlowGraph, RegisterModel, MemoryLocations, boolean) with
 * memory}, a store and a load of the same {@link MemoryLocations location} are a
 * dependency too: a value carried round a loop through memory (a field updated across a
 * call, a slot, {@code hist[x]++}) closes a recurrence like one carried in a register, with
 * store forwarding on its cycle. These dependencies are kept apart from register ones
 * ({@link #memoryDependencies} and {@link #loopCarriedMemoryDependencies}).
 * {@link #dependencies} and {@link #loopCarriedDependencies}
 * are registers' alone, while recurrences follow both. Straight-line chains also follow
 * a spilled register's value through its frame slot to its reload.
 */
public final class DependencyGraph {

    /**
     * A cycle of dependent instructions closed by a loop-carried dependency.
     *
     * @param loop     the index of the loop in {@link ControlFlowGraph#loops()}
     * @param register the register carrying the value from one iteration to the next
     * @param cycle    instruction indexes, from the one using the carried value to the one
     *                 producing it
     */
    public record Recurrence(int loop, String register, List<Integer> cycle, Carrier carrier) {
        public Recurrence {
            cycle = List.copyOf(cycle);
        }

        /** A recurrence carried in {@code register}. */
        public Recurrence(int loop, String register, List<Integer> cycle) {
            this(loop, register, cycle, Carrier.REGISTER);
        }

        public int length() {
            return cycle.size();
        }
    }

    /** What carries a recurrence's value from one iteration to the next. */
    public enum Carrier {
        /** A register, named by {@link Recurrence#register()}. */
        REGISTER,
        /**
         * Memory: a store, then a load of the same location on the next iteration, whose
         * address {@link Recurrence#register()} gives. Every iteration's load waits for the
         * last one's store.
         */
        MEMORY,
        /**
         * Memory at an address indexed by a value the loop changes ({@code hist[x]++}), or a
         * cycle through such accesses: a recurrence only when the indexes repeat.
         */
        INDEXED_MEMORY,
    }

    private record CarriedDependency(int writer, String register) {}

    private final ControlFlowGraph controlFlow;
    private final RegisterUsage[] usage;
    // The registers' reaching definitions, numbering the registers written.
    private final ReachingDefinitions registerDefinitions;
    private final int[][] dependencies;
    // Each instruction's within-iteration memory writers, exact and indexed locations.
    private final int[][] memoryDependencies;
    private final int[][] indexedDependencies;
    private final MemoryLocations memory;
    // The within-iteration writers of the registers each instruction stores to memory.
    private final int[][] storedDependencies;
    private final List<List<CarriedDependency>> carried;
    // Each instruction's loop-carried writers, distinct and sorted.
    private final int[][] carriedWriters;
    // Instruction indexes in topological order for within-iteration dependencies:
    // blocks in reverse postorder, instructions in order within each.
    private final int[] order;
    private final int[] positionOf;
    private final int[] chainLength;
    private final int[] longest;
    private final boolean[] extended;
    // Found on first use: the indexed graph's are never needed whole (indexedRecurrences()).
    private volatile List<Recurrence> recurrences;
    // users[i]: the instructions whose within-iteration dependencies include i, ascending;
    // built on first use.
    private volatile int[][] users;

    /**
     * Reaching definitions of the registers alone: the same in every graph of a method,
     * with memory or without, so solved once and shared ({@link MethodGraphs} keeps one).
     */
    static final class RegisterFlow {
        final ControlFlowGraph controlFlow;
        final RegisterUsage[] usage;
        // Each instruction's registers read, sorted, as the solution indexes them.
        final String[][] reads;
        final ReachingDefinitions definitions;

        RegisterFlow(ControlFlowGraph controlFlow, RegisterModel registers) {
            this.controlFlow = controlFlow;
            List<Instruction> instructions = controlFlow.instructions();
            int size = instructions.size();
            usage = new RegisterUsage[size];
            reads = new String[size][];
            String[][] writes = new String[size][];
            boolean[] known = new boolean[size];
            String stackPointer = registers.stackPointer().orElse(null);
            for (int i = 0; i < size; i++) {
                usage[i] = registers.usage(instructions.get(i));
                reads[i] = sortedDistinct(usage[i].reads(), NO_LOCATIONS);
                writes[i] = withoutStackPointer(distinct(usage[i].writes(), NO_LOCATIONS), stackPointer);
                known[i] = usage[i].known();
            }
            definitions = new ReachingDefinitions(controlFlow, known, reads, writes);
        }
    }

    // The stack pointer carries no value from one instruction to another. Compiled Java code
    // sets it in the prologue and every push around a call has its pop (stp x0, x14,
    // [sp, #-0x10]! ... ldp x0, x14, [sp], #0x10; push/pop, call/ret on x86), so it is the
    // same at every instruction of the body: the frame's base, not a value the code
    // computes. Written by a push, it would make what's loaded from the stack after it depend
    // on the registers pushed, and close cycles through sp round every loop with a slow-path
    // call: 78% of the recurrences of a javac recording, none of them real.
    private static String[] withoutStackPointer(String[] writes, String stackPointer) {
        if (stackPointer == null) {
            return writes;
        }
        for (int k = 0; k < writes.length; k++) {
            if (writes[k].equals(stackPointer)) {
                if (writes.length == 1) {
                    return NO_LOCATIONS;
                }
                String[] without = new String[writes.length - 1];
                System.arraycopy(writes, 0, without, 0, k);
                System.arraycopy(writes, k + 1, without, k, writes.length - k - 1);
                return without;
            }
        }
        return writes;
    }

    // The graph with memory if memory isn't null, else the register graph.
    private static DependencyGraph build(ControlFlowGraph controlFlow, RegisterFlow registerFlow, MemoryLocations memory,
            boolean indexed) {
        DependencyGraph registers = new DependencyGraph(controlFlow, registerFlow);
        return memory == null ? registers : new DependencyGraph(registers, registerFlow, memory, indexed);
    }

    // The register graph: dependencies through registers alone.
    private DependencyGraph(ControlFlowGraph controlFlow, RegisterFlow registerFlow) {
        if (registerFlow.controlFlow != controlFlow) {
            throw new IllegalArgumentException("register flow of another control flow graph");
        }
        this.controlFlow = controlFlow;
        this.memory = null;
        this.registerDefinitions = registerFlow.definitions;
        int size = controlFlow.instructions().size();
        RegisterUsage[] usage = registerFlow.usage;
        this.usage = usage;
        String[][] sortedReads = registerFlow.reads;
        ReachingDefinitions definitions = registerFlow.definitions;
        this.dependencies = new int[size][];
        this.memoryDependencies = new int[size][];
        this.indexedDependencies = new int[size][];
        this.storedDependencies = new int[size][];
        this.carried = new ArrayList<>(size);
        // The writers reaching each read are sorted already: unions and differences are
        // merges, and a lone read's writers are used as they are (all are only read).
        int[][] forwardHere = new int[8][];
        int[][] storedHere = new int[8][];
        int[] merged = new int[64];
        for (int i = 0; i < size; i++) {
            String[] reads = sortedReads[i];
            if (reads.length > forwardHere.length) {
                forwardHere = new int[reads.length][];
                storedHere = new int[reads.length][];
            }
            Set<String> storedRegisters = usage[i].stored();
            int storedCount = 0;
            List<CarriedDependency> carriedHere = null;
            for (int r = 0; r < reads.length; r++) {
                int[] forward = definitions.forward(i, r);
                forwardHere[r] = forward;
                if (!storedRegisters.isEmpty() && storedRegisters.contains(reads[r])) {
                    storedHere[storedCount++] = forward;
                }
                carriedHere = addCarried(carriedHere, forward, definitions.all(i, r), reads[r]);
            }
            dependencies[i] = union(forwardHere, reads.length);
            storedDependencies[i] = union(storedHere, storedCount);
            memoryDependencies[i] = NONE;
            indexedDependencies[i] = NONE;
            carried.add(carriedHere == null ? List.of() : carriedHere);
        }
        this.carriedWriters = new int[size][];
        for (int i = 0; i < size; i++) {
            carriedWriters[i] = carriedWriters(carried.get(i), false);
        }

        this.order = new int[size];
        this.positionOf = new int[size];
        int position = 0;
        for (int block : controlFlow.reversePostorder()) {
            ControlFlowGraph.BasicBlock basicBlock = controlFlow.blocks().get(block);
            for (int i = basicBlock.start(); i < basicBlock.end(); i++) {
                order[position] = i;
                positionOf[i] = position++;
            }
        }

        this.chainLength = new int[size];
        this.longest = new int[size];
        this.extended = new boolean[size];
        chains(controlFlow, order, positionOf, dependencies, null, chainLength, longest, extended);
    }

    /**
     * {@code registers}' graph with dependencies through {@code memory}'s locations added.
     * Everything through registers alone (dependencies, stores' dependencies, carried
     * writers) is the same as {@code registers}', so it is shared, not rebuilt; only the
     * locations' reaching definitions are solved. Straight-line chains are shared too
     * unless a load reads a frame slot a store reaches within the iteration: chains follow
     * a spilled value through its slot to its reload, so then they are found again.
     */
    private DependencyGraph(DependencyGraph registers, RegisterFlow registerFlow, MemoryLocations memory,
            boolean indexed) {
        if (registers.memory != null || registerFlow.controlFlow != registers.controlFlow) {
            throw new IllegalArgumentException("not the register graph of this register flow");
        }
        this.controlFlow = registers.controlFlow;
        this.memory = memory;
        this.usage = registers.usage;
        this.registerDefinitions = registers.registerDefinitions;
        this.dependencies = registers.dependencies;
        this.storedDependencies = registers.storedDependencies;
        this.carriedWriters = registers.carriedWriters;
        this.order = registers.order;
        this.positionOf = registers.positionOf;
        int size = order.length;
        String[][] locationReads = new String[size][];
        String[][] locationWrites = new String[size][];
        boolean[] known = new boolean[size];
        for (int i = 0; i < size; i++) {
            locationReads[i] = sortedDistinct(List.of(), memory.loads(i, indexed));
            locationWrites[i] = distinct(List.of(), memory.stores(i, indexed));
            known[i] = usage[i].known();
        }
        ReachingDefinitions locations = new ReachingDefinitions(controlFlow, known, locationReads, locationWrites, memory);
        this.memoryDependencies = new int[size][];
        this.indexedDependencies = new int[size][];
        this.carried = new ArrayList<>(size);
        BitSet forwardMemory = new BitSet();
        BitSet forwardIndexed = new BitSet();
        BitSet forwardFrame = new BitSet();
        // Each instruction's within-iteration writers of the frame slots it loads, null for none.
        int[][] frameWriters = null;
        for (int i = 0; i < size; i++) {
            String[] here = locationReads[i];
            if (here.length == 0) {
                memoryDependencies[i] = NONE;
                indexedDependencies[i] = NONE;
                carried.add(registers.carried.get(i));
                continue;
            }
            for (int b = 0; b < here.length; b++) {
                boolean isIndexed = MemoryLocations.isIndexed(here[b]);
                BitSet into = isIndexed ? forwardIndexed : forwardMemory;
                boolean frame = !isIndexed && memory.isFrame(here[b]);
                for (int definition : locations.forward(i, b)) {
                    into.set(definition);
                    if (frame) {
                        forwardFrame.set(definition);
                    }
                }
            }
            if (!forwardFrame.isEmpty()) {
                if (frameWriters == null) {
                    frameWriters = new int[size][];
                }
                frameWriters[i] = toArray(forwardFrame);
                forwardFrame.clear();
            }
            forwardMemory.or(forwardIndexed);
            memoryDependencies[i] = toArray(forwardMemory);
            indexedDependencies[i] = toArray(forwardIndexed);
            forwardMemory.clear();
            forwardIndexed.clear();
            // Carried dependencies of the registers and locations read, in the order of
            // their names, as one sorted list (no location is a register).
            String[] registerReads = registerFlow.reads[i];
            List<CarriedDependency> carriedHere = null;
            int a = 0;
            int b = 0;
            while (a < registerReads.length || b < here.length) {
                if (b == here.length || a < registerReads.length && registerReads[a].compareTo(here[b]) < 0) {
                    carriedHere = addCarried(carriedHere, registerFlow.definitions.forward(i, a),
                            registerFlow.definitions.all(i, a), registerReads[a]);
                    a++;
                } else {
                    carriedHere = addCarried(carriedHere, locations.forward(i, b), locations.all(i, b), here[b]);
                    b++;
                }
            }
            carried.add(carriedHere == null ? List.of() : carriedHere);
        }
        if (frameWriters == null) {
            this.chainLength = registers.chainLength;
            this.longest = registers.longest;
            this.extended = registers.extended;
        } else {
            this.chainLength = new int[size];
            this.longest = new int[size];
            this.extended = new boolean[size];
            chains(controlFlow, order, positionOf, dependencies, frameWriters, chainLength, longest, extended);
        }
    }

    // Adds the writers of read `name` that reach only round a retreating edge (in `all` but
    // not `forward`) to `carried`, created if need be; `scratch` is clear before and after.
    private static List<CarriedDependency> addCarried(List<CarriedDependency> carried, int[] forward, int[] all,
            String name) {
        // The writers in `all` but not `forward`, in `all`'s order: a merge, both ascending.
        if (all == forward || all.length == 0) {
            return carried;
        }
        int f = 0;
        for (int definition : all) {
            while (f < forward.length && forward[f] < definition) {
                f++;
            }
            if (f < forward.length && forward[f] == definition) {
                continue;
            }
            if (carried == null) {
                carried = new ArrayList<>();
            }
            carried.add(new CarriedDependency(definition, name));
        }
        return carried;
    }

    // Each instruction's longest straight-line chain in topological `order`: the chain of its
    // longest writer (through `dependencies`, and `frameWriters` if not null: stores of the
    // frame slots it loads) in its own innermost loop, latest of equals, plus itself.
    private static void chains(ControlFlowGraph controlFlow, int[] order, int[] positionOf, int[][] dependencies,
            int[][] frameWriters, int[] chainLength, int[] longest, boolean[] extended) {
        for (int i : order) {
            int loop = controlFlow.innermostLoop(controlFlow.blockOf(i));
            int best = longestWriter(controlFlow, loop, dependencies[i], -1, chainLength, positionOf);
            if (frameWriters != null && frameWriters[i] != null) {
                best = longestWriter(controlFlow, loop, frameWriters[i], best, chainLength, positionOf);
            }
            chainLength[i] = best < 0 ? 1 : chainLength[best] + 1;
            longest[i] = best;
        }
        for (int predecessor : longest) {
            if (predecessor >= 0) {
                extended[predecessor] = true;
            }
        }
    }

    private static int longestWriter(ControlFlowGraph controlFlow, int loop, int[] writers, int best,
            int[] chainLength, int[] positionOf) {
        for (int dependency : writers) {
            if (controlFlow.innermostLoop(controlFlow.blockOf(dependency)) != loop) {
                continue;
            }
            if (best < 0 || chainLength[dependency] > chainLength[best]
                    || (chainLength[dependency] == chainLength[best] && positionOf[dependency] > positionOf[best])) {
                best = dependency;
            }
        }
        return best;
    }

    private static final String[] NO_LOCATIONS = new String[0];
    private static final int[] NONE = new int[0];

    // The distinct strings of both, sorted.
    private static String[] sortedDistinct(Collection<String> registers, String[] locations) {
        if (locations.length == 0 && registers instanceof Set) {
            // Distinct already: only sorted, by insertion (a handful).
            if (registers.isEmpty()) {
                return NO_LOCATIONS;
            }
            String[] sorted = registers.toArray(NO_LOCATIONS);
            for (int k = 1; k < sorted.length; k++) {
                String value = sorted[k];
                int j = k - 1;
                while (j >= 0 && sorted[j].compareTo(value) > 0) {
                    sorted[j + 1] = sorted[j];
                    j--;
                }
                sorted[j + 1] = value;
            }
            return sorted;
        }
        String[] all = new String[registers.size() + locations.length];
        int n = 0;
        for (String register : registers) {
            all[n++] = register;
        }
        System.arraycopy(locations, 0, all, n, locations.length);
        Arrays.sort(all);
        int distinct = 0;
        for (int k = 0; k < all.length; k++) {
            if (distinct == 0 || !all[k].equals(all[distinct - 1])) {
                all[distinct++] = all[k];
            }
        }
        return distinct == all.length ? all : Arrays.copyOf(all, distinct);
    }

    // The distinct strings of both, in order of first appearance (a handful: a linear scan).
    private static String[] distinct(Collection<String> registers, String[] locations) {
        if (locations.length == 0 && registers instanceof Set) {
            return registers.isEmpty() ? NO_LOCATIONS : registers.toArray(NO_LOCATIONS);
        }
        String[] all = new String[registers.size() + locations.length];
        int n = 0;
        for (String register : registers) {
            n = addIfAbsent(all, n, register);
        }
        for (String location : locations) {
            n = addIfAbsent(all, n, location);
        }
        return n == all.length ? all : Arrays.copyOf(all, n);
    }

    private static int addIfAbsent(String[] into, int n, String value) {
        for (int k = 0; k < n; k++) {
            if (into[k].equals(value)) {
                return n;
            }
        }
        into[n] = value;
        return n + 1;
    }

    // The set bits, ascending.
    // The sorted, distinct union of the first `count` sorted, distinct arrays: one of them
    // itself when the others add nothing.
    private static int[] union(int[][] arrays, int count) {
        int[] result = NONE;
        for (int k = 0; k < count; k++) {
            result = union(result, arrays[k]);
        }
        return result;
    }

    private static int[] union(int[] a, int[] b) {
        if (b.length == 0 || a == b) {
            return a;
        }
        if (a.length == 0) {
            return b;
        }
        int[] result = new int[a.length + b.length];
        int n = 0;
        int i = 0;
        int j = 0;
        while (i < a.length && j < b.length) {
            if (a[i] < b[j]) {
                result[n++] = a[i++];
            } else if (b[j] < a[i]) {
                result[n++] = b[j++];
            } else {
                result[n++] = a[i++];
                j++;
            }
        }
        while (i < a.length) {
            result[n++] = a[i++];
        }
        while (j < b.length) {
            result[n++] = b[j++];
        }
        if (n == a.length) {
            return a;
        }
        if (n == b.length) {
            return b;
        }
        return n == result.length ? result : Arrays.copyOf(result, n);
    }

    private static int[] toArray(BitSet bits) {
        int count = bits.cardinality();
        if (count == 0) {
            return NONE;
        }
        int[] result = new int[count];
        int n = 0;
        for (int bit = bits.nextSetBit(0); bit >= 0; bit = bits.nextSetBit(bit + 1)) {
            result[n++] = bit;
        }
        return result;
    }

    // Carried writers of registers or memory locations, distinct and sorted.
    private static int[] carriedWriters(List<CarriedDependency> carried, boolean memory) {
        if (carried.isEmpty()) {
            return NONE;
        }
        int[] writers = new int[carried.size()];
        int n = 0;
        for (CarriedDependency dependency : carried) {
            if (MemoryLocations.isLocation(dependency.register()) == memory) {
                writers[n++] = dependency.writer();
            }
        }
        Arrays.sort(writers, 0, n);
        int distinct = 0;
        for (int k = 0; k < n; k++) {
            if (distinct == 0 || writers[k] != writers[distinct - 1]) {
                writers[distinct++] = writers[k];
            }
        }
        return distinct == 0 ? NONE : Arrays.copyOf(writers, distinct);
    }

    /** Builds the graph for {@code instructions}, which must be in address order. */
    public static DependencyGraph of(List<Instruction> instructions, RegisterModel registers) {
        ControlFlowGraph controlFlow = ControlFlowGraph.of(instructions);
        return new DependencyGraph(controlFlow, new RegisterFlow(controlFlow, registers));
    }

    /** Builds the graph for the instructions of {@code controlFlow}. */
    public static DependencyGraph of(ControlFlowGraph controlFlow, RegisterModel registers) {
        return new DependencyGraph(controlFlow, new RegisterFlow(controlFlow, registers));
    }

    /**
     * Builds the graph for the instructions of {@code controlFlow} with dependencies through
     * {@code memory}'s exact locations and, if {@code indexed}, its indexed ones too: as if
     * every indexed access met the last one of its location, as it does when the indexes all
     * repeat.
     */
    public static DependencyGraph of(ControlFlowGraph controlFlow, RegisterModel registers, MemoryLocations memory,
            boolean indexed) {
        return build(controlFlow, new RegisterFlow(controlFlow, registers), memory, indexed);
    }

    /** The register graph, reusing a method's register solution. */
    static DependencyGraph of(ControlFlowGraph controlFlow, RegisterFlow registers) {
        return new DependencyGraph(controlFlow, registers);
    }

    /**
     * {@code registers}' graph (the register graph of {@code flow}) with dependencies through
     * {@code memory}, sharing everything through registers alone.
     */
    static DependencyGraph withMemory(DependencyGraph registers, RegisterFlow flow, MemoryLocations memory,
            boolean indexed) {
        return new DependencyGraph(registers, flow, memory, indexed);
    }

    // The smallest loop containing blocks a and b (the first of equals), or -1, given each
    // block's loops smallest first.
    private int commonLoop(int[][] loopsOfBlock, int a, int b) {
        List<ControlFlowGraph.Loop> loops = controlFlow.loops();
        for (int loop : loopsOfBlock[a]) {
            if (loops.get(loop).contains(b)) {
                return loop;
            }
        }
        return -1;
    }

    // Each block's loops, smallest first, equals in loop order.
    private int[][] loopsOfBlocks() {
        List<ControlFlowGraph.Loop> loops = controlFlow.loops();
        int blocks = controlFlow.blocks().size();
        // Loops by size, equals in loop order, so each block's list comes out sorted: sorted
        // as size << 32 | loop, then unpacked.
        long[] keys = new long[loops.size()];
        for (int loop = 0; loop < keys.length; loop++) {
            keys[loop] = (long) loops.get(loop).size() << 32 | loop;
        }
        Arrays.sort(keys);
        int[] bySize = new int[keys.length];
        for (int i = 0; i < keys.length; i++) {
            bySize[i] = (int) keys[i];
        }
        int[] counts = new int[blocks];
        for (ControlFlowGraph.Loop loop : loops) {
            BitSet members = loop.blocks();
            for (int block = members.nextSetBit(0); block >= 0; block = members.nextSetBit(block + 1)) {
                counts[block]++;
            }
        }
        int[][] result = new int[blocks][];
        for (int block = 0; block < blocks; block++) {
            result[block] = counts[block] == 0 ? NONE : new int[counts[block]];
            counts[block] = 0;
        }
        for (int loop : bySize) {
            BitSet members = loops.get(loop).blocks();
            for (int block = members.nextSetBit(0); block >= 0; block = members.nextSetBit(block + 1)) {
                result[block][counts[block]++] = loop;
            }
        }
        return result;
    }

    // Every recurrence, or with onlyIndexed only those carried through indexed memory: then
    // only dependencies carried through locations are followed (a register's recurrence is
    // carried in the register). Leaving the others out changes no distance: a scan covers
    // the positions up to the furthest writer it is for, and distances there depend only on
    // what comes before them.
    private List<Recurrence> findRecurrences(boolean onlyIndexed) {
        List<Recurrence> found = new ArrayList<>();
        int size = order.length;
        // Each loop's last instruction in reverse postorder: no path inside the loop goes past it.
        List<ControlFlowGraph.Loop> loops = controlFlow.loops();
        int[] lastPosition = new int[loops.size()];
        Arrays.fill(lastPosition, -1);
        for (int p = 0; p < size; p++) {
            int block = controlFlow.blockOf(order[p]);
            for (int loop = 0; loop < loops.size(); loop++) {
                if (loops.get(loop).contains(block)) {
                    lastPosition[loop] = p;
                }
            }
        }
        // Longest within-iteration path from a user, inside a loop. Reused between
        // dependencies: only the scanned range is reset, and a dependency with the same
        // user and loop as the last one reuses its distances.
        int[] distance = new int[size];
        int[] parent = new int[size];
        // Whether the longest path to an instruction takes an indexed memory dependency.
        boolean[] viaIndexed = new boolean[size];
        int scannedUser = -1;
        int scannedLoop = -1;
        // The last position scanned: no path to a writer goes past the writer's position, as
        // reverse postorder orders forward edges, so a scan stops at the user's furthest
        // writer in the loop.
        int scannedLimit = -1;
        int[][] loopsOfBlock = loopsOfBlocks();
        int[] loopOf = new int[0];
        for (int user = 0; user < size; user++) {
            List<CarriedDependency> fromUser = carried.get(user);
            if (onlyIndexed) {
                fromUser = throughLocations(fromUser);
            }
            if (fromUser.isEmpty()) {
                continue;
            }
            if (loopOf.length < fromUser.size()) {
                loopOf = new int[fromUser.size()];
            }
            for (int k = 0; k < fromUser.size(); k++) {
                loopOf[k] = commonLoop(loopsOfBlock, controlFlow.blockOf(user),
                        controlFlow.blockOf(fromUser.get(k).writer()));
            }
            for (int k = 0; k < fromUser.size(); k++) {
                CarriedDependency dependency = fromUser.get(k);
                int loop = loopOf[k];
                if (loop < 0) {
                    continue;
                }
                if (user != scannedUser || loop != scannedLoop) {
                    if (scannedUser >= 0) {
                        distance[scannedUser] = 0;
                        for (int p = positionOf[scannedUser] + 1; p <= scannedLimit; p++) {
                            distance[order[p]] = 0;
                        }
                    }
                    int limit = -1;
                    for (int j = 0; j < fromUser.size(); j++) {
                        if (loopOf[j] == loop) {
                            limit = Math.max(limit, positionOf[fromUser.get(j).writer()]);
                        }
                    }
                    limit = Math.min(limit, lastPosition[loop]);
                    scannedUser = user;
                    scannedLoop = loop;
                    scannedLimit = limit;
                    ControlFlowGraph.Loop body = loops.get(loop);
                    distance[user] = 1;
                    parent[user] = -1;
                    viaIndexed[user] = false;
                    for (int p = positionOf[user] + 1; p <= limit; p++) {
                        int i = order[p];
                        if (!body.contains(controlFlow.blockOf(i))) {
                            continue;
                        }
                        for (int previous : dependencies[i]) {
                            if (distance[previous] > 0 && distance[previous] + 1 > distance[i]) {
                                distance[i] = distance[previous] + 1;
                                parent[i] = previous;
                                viaIndexed[i] = viaIndexed[previous];
                            }
                        }
                        for (int previous : memoryDependencies[i]) {
                            if (distance[previous] > 0 && distance[previous] + 1 > distance[i]) {
                                distance[i] = distance[previous] + 1;
                                parent[i] = previous;
                                viaIndexed[i] = viaIndexed[previous]
                                        || Arrays.binarySearch(indexedDependencies[i], previous) >= 0;
                            }
                        }
                    }
                }
                if (distance[dependency.writer()] == 0) {
                    continue;
                }
                List<Integer> cycle = new ArrayList<>();
                for (int i = dependency.writer(); i >= 0; i = parent[i]) {
                    cycle.add(i);
                }
                Collections.reverse(cycle);
                String carrier = dependency.register();
                if (!MemoryLocations.isLocation(carrier)) {
                    // Carried in a register, whatever the path: one through indexed accesses
                    // isn't certain, but its carrier is the register.
                    found.add(new Recurrence(loop, carrier, cycle, Carrier.REGISTER));
                } else {
                    Carrier kind = MemoryLocations.isIndexed(carrier) || viaIndexed[dependency.writer()]
                            ? Carrier.INDEXED_MEMORY : Carrier.MEMORY;
                    if (!onlyIndexed || kind == Carrier.INDEXED_MEMORY) {
                        found.add(new Recurrence(loop, memory.text(carrier), cycle, kind));
                    }
                }
            }
        }
        return List.copyOf(found);
    }

    // The dependencies carried through memory locations, not registers.
    private static List<CarriedDependency> throughLocations(List<CarriedDependency> carried) {
        List<CarriedDependency> locations = null;
        for (CarriedDependency dependency : carried) {
            if (MemoryLocations.isLocation(dependency.register())) {
                if (locations == null) {
                    locations = new ArrayList<>();
                }
                locations.add(dependency);
            }
        }
        return locations == null ? List.of() : locations;
    }

    public ControlFlowGraph controlFlow() {
        return controlFlow;
    }

    public int size() {
        return order.length;
    }

    public Instruction instruction(int index) {
        return controlFlow.instructions().get(index);
    }

    /** The registers instruction {@code index} reads and writes, worked out once when the graph was built. */
    RegisterUsage usage(int index) {
        return usage[index];
    }

    /** The writers whose values reach instruction {@code index} within one pass through the code. */
    public int[] dependencies(int index) {
        return dependencies[index].clone();
    }

    /**
     * The instructions that depend on instruction {@code index} within one pass through the
     * code: the inverse of {@link #dependencies}, ascending. The array is shared: callers
     * must not change it.
     */
    int[] users(int index) {
        int[][] all = users;
        if (all == null) {
            int[] counts = new int[dependencies.length];
            for (int[] writers : dependencies) {
                for (int writer : writers) {
                    counts[writer]++;
                }
            }
            all = new int[dependencies.length][];
            for (int i = 0; i < all.length; i++) {
                all[i] = counts[i] == 0 ? NONE : new int[counts[i]];
                counts[i] = 0;
            }
            for (int user = 0; user < dependencies.length; user++) {
                for (int writer : dependencies[user]) {
                    all[writer][counts[writer]++] = user;
                }
            }
            users = all;
        }
        return all[index];
    }

    /**
     * The stores whose values instruction {@code index} loads within one pass through the
     * code: empty unless the graph was built with memory.
     */
    public int[] memoryDependencies(int index) {
        return memoryDependencies[index].clone();
    }

    /**
     * The register the location a memory recurrence is carried through is addressed from
     * ({@code sp} for a spill slot); empty for a register's recurrence, or a location
     * addressed from a loaded pointer.
     */
    public Optional<String> carrierRoot(Recurrence recurrence) {
        if (memory == null || recurrence.carrier() == Carrier.REGISTER) {
            return Optional.empty();
        }
        for (CarriedDependency dependency : carried.get(recurrence.cycle().get(0))) {
            if (dependency.writer() == recurrence.cycle().get(recurrence.length() - 1)
                    && MemoryLocations.isLocation(dependency.register())) {
                return memory.root(dependency.register());
            }
        }
        return Optional.empty();
    }

    /** The stores reaching this load only across a retreating edge, empty for a register-only graph. */
    public int[] loopCarriedMemoryDependencies(int index) {
        return carriedWriters(carried.get(index), true);
    }

    /** The writers whose values reach instruction {@code index} only from a previous loop iteration. */
    public int[] loopCarriedDependencies(int index) {
        return carriedWriters[index].clone();
    }

    /**
     * As {@link #dependencies}, without copying: the array is shared, and callers must not
     * change it.
     */
    int[] writersOf(int index) {
        return dependencies[index];
    }

    /**
     * As {@link #loopCarriedDependencies}, without copying: the array is shared, and callers
     * must not change it.
     */
    int[] carriedWritersOf(int index) {
        return carriedWriters[index];
    }

    /**
     * The instructions in {@code body} writing {@code register} whose values reach {@code
     * user}, within an iteration or round a loop, ascending: the union of {@link #writersOf}
     * and {@link #carriedWritersOf}, both sorted, merged without a set.
     */
    int[] writersIn(int user, String register, BitSet body) {
        // Whether a writer writes the register: by number (a writer's usage is known, and
        // every register a known instruction writes is numbered).
        int id = registerDefinitions.nameId(register);
        if (id < 0) {
            return NONE;
        }
        int[] within = dependencies[user];
        int[] carried = carriedWriters[user];
        int[] writers = null;
        int count = 0;
        int a = 0;
        int b = 0;
        while (a < within.length || b < carried.length) {
            int writer;
            if (b == carried.length || a < within.length && within[a] < carried[b]) {
                writer = within[a++];
            } else if (a == within.length || carried[b] < within[a]) {
                writer = carried[b++];
            } else {
                writer = within[a++];
                b++;
            }
            if (body.get(writer) && registerDefinitions.writes(writer, id)) {
                if (writers == null) {
                    writers = new int[within.length + carried.length];
                }
                writers[count++] = writer;
            }
        }
        return writers == null ? NONE : count == writers.length ? writers : Arrays.copyOf(writers, count);
    }

    /** The length, in instructions, of the longest straight-line chain ending at {@code index}. */
    public int chainLength(int index) {
        return chainLength[index];
    }

    /** Whether some later instruction's longest straight-line chain runs through {@code index}. */
    boolean isExtended(int index) {
        return extended[index];
    }

    /** As {@link #longestChainEndingAt}, unboxed. */
    int[] longestChainArray(int index) {
        int[] chain = new int[chainLength[index]];
        int n = chain.length;
        for (int i = index; i >= 0; i = longest[i]) {
            chain[--n] = i;
        }
        return chain;
    }

    /** The indexes on the longest straight-line chain ending at {@code index}, first to last. */
    public List<Integer> longestChainEndingAt(int index) {
        List<Integer> chain = new ArrayList<>(chainLength[index]);
        for (int i = index; i >= 0; i = longest[i]) {
            chain.add(i);
        }
        Collections.reverse(chain);
        return chain;
    }

    /** Every loop-carried cycle, one per loop-carried dependency that closes one. */
    public List<Recurrence> recurrences() {
        List<Recurrence> found = recurrences;
        if (found == null) {
            found = findRecurrences(false);
            recurrences = found;
        }
        return found;
    }

    /**
     * The {@link Carrier#INDEXED_MEMORY} recurrences of {@link #recurrences()}, in the same
     * order, found without the rest: only dependencies carried through memory can close
     * one.
     */
    List<Recurrence> indexedRecurrences() {
        List<Recurrence> found = recurrences;
        if (found != null) {
            return found.stream().filter(r -> r.carrier() == Carrier.INDEXED_MEMORY).toList();
        }
        return findRecurrences(true);
    }

    /**
     * Everything instruction {@code index}'s result depends on within one iteration of
     * {@code loop}: starting from {@code index}, follow the writers of every register each
     * instruction reads, through loads and address arithmetic as well as the arithmetic,
     * without leaving the loop or following loop-carried dependencies. In address order,
     * {@code index} included.
     */
    public List<Integer> dependenciesWithin(int index, int loop) {
        ControlFlowGraph.Loop body = controlFlow.loops().get(loop);
        BitSet seen = new BitSet();
        ArrayDeque<Integer> work = new ArrayDeque<>();
        seen.set(index);
        work.push(index);
        while (!work.isEmpty()) {
            int next = work.pop();
            for (int[] writers : new int[][] {dependencies[next], memoryDependencies[next]}) {
                for (int writer : writers) {
                    if (!seen.get(writer) && body.contains(controlFlow.blockOf(writer))) {
                        seen.set(writer);
                        work.push(writer);
                    }
                }
            }
        }
        return seen.stream().boxed().toList();
    }

    /**
     * The stores in {@code loop} that write out a value produced by one of {@code chain}'s
     * instructions in the same iteration: those whose stored register, not just an
     * address register, was written by the chain. In address order.
     */
    public List<Integer> storesOf(Collection<Integer> chain, int loop) {
        ControlFlowGraph.Loop body = controlFlow.loops().get(loop);
        BitSet members = new BitSet();
        chain.forEach(members::set);
        List<Integer> stores = new ArrayList<>();
        for (int i = 0; i < size(); i++) {
            if (members.get(i) || !body.contains(controlFlow.blockOf(i))) {
                continue;
            }
            for (int writer : storedDependencies[i]) {
                if (members.get(writer)) {
                    stores.add(i);
                    break;
                }
            }
        }
        return stores;
    }
}
