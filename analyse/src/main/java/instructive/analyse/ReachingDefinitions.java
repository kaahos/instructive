package instructive.analyse;

import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Reaching definitions of a set of names, registers or memory locations, at every
 * instruction: for each name an instruction reads, the instructions whose writes of it reach
 * there, around the whole graph ({@link #all}) and without retreating edges
 * ({@link #forward}). Definitions of different names never interact, so registers and
 * memory locations can be solved apart and the results put together, and one register
 * solution serves every graph of a method.
 *
 * <p>Every (instruction, name written) pair is a definition. A name's definitions are
 * numbered contiguously, in instruction order: killing a name clears its range, and its
 * reaching writers are the set bits in that range, in ascending instruction order. An
 * instruction whose usage is unknown defines nothing and kills everything.
 */
final class ReachingDefinitions {

    private static final int[] NONE = new int[0];
    private static final int[][] NO_READS = new int[0][];

    private final int[][][] all;
    private final int[][][] forward;
    // Each name written by a known instruction, numbered; each instruction's written names.
    private final Map<String, Integer> ids;
    private final int[][] writtenIds;

    /**
     * Solves for {@code reads[i]} at each instruction {@code i}, given what each writes
     * ({@code writes[i]}, distinct) and whether its usage is {@code known}.
     */
    ReachingDefinitions(ControlFlowGraph controlFlow, boolean[] known, String[][] reads, String[][] writes) {
        this(controlFlow, known, reads, writes, null);
    }

    ReachingDefinitions(ControlFlowGraph controlFlow, boolean[] known, String[][] reads, String[][] writes,
            MemoryLocations memory) {
        int size = reads.length;
        // Names, and how many definitions each has.
        Map<String, Integer> ids = new HashMap<>();
        this.ids = ids;
        int[] counts = new int[16];
        for (int i = 0; i < size; i++) {
            if (!known[i]) {
                continue;
            }
            for (String name : writes[i]) {
                Integer id = ids.get(name);
                if (id == null) {
                    id = ids.size();
                    ids.put(name, id);
                    if (id == counts.length) {
                        counts = java.util.Arrays.copyOf(counts, id * 2);
                    }
                }
                counts[id]++;
            }
        }
        int names = ids.size();
        int[] start = new int[names + 1];
        for (int n = 0; n < names; n++) {
            start[n + 1] = start[n] + counts[n];
        }
        int total = start[names];
        // Each definition's instruction; each instruction's written names and definitions.
        int[] instruction = new int[total];
        int[][] writtenIds = new int[size][];
        this.writtenIds = writtenIds;
        int[][] definitions = new int[size][];
        int[] next = java.util.Arrays.copyOf(start, names);
        for (int i = 0; i < size; i++) {
            if (!known[i] || writes[i].length == 0) {
                writtenIds[i] = NONE;
                definitions[i] = NONE;
                continue;
            }
            writtenIds[i] = new int[writes[i].length];
            definitions[i] = new int[writes[i].length];
            for (int k = 0; k < writes[i].length; k++) {
                int id = ids.get(writes[i][k]);
                int definition = next[id]++;
                instruction[definition] = i;
                writtenIds[i][k] = id;
                definitions[i][k] = definition;
            }
        }
        // Moving the stack pointer kills the frame's definitions but leaves, for
        // instance, a field stored before a call visible to a load after it: the frame's
        // names, and the definitions of them.
        BitSet frame = new BitSet();
        int[] frameIds = NONE;
        if (memory != null) {
            int[] found = new int[names];
            int n = 0;
            for (Map.Entry<String, Integer> entry : ids.entrySet()) {
                if (MemoryLocations.outsideSlot(entry.getKey())) {
                    int id = entry.getValue();
                    frame.set(start[id], start[id + 1]);
                    found[n++] = id;
                }
            }
            frameIds = n == 0 ? NONE : java.util.Arrays.copyOf(found, n);
        }
        // Each block's effect: the definitions it generates, and the names whose definitions
        // it kills (all of them after an instruction of unknown usage). Kept as lists, not as
        // sets as wide as every definition: a block writes a few names.
        List<ControlFlowGraph.BasicBlock> blocks = controlFlow.blocks();
        Effect[] effects = new Effect[blocks.size()];
        BitSet generated = new BitSet(total);
        boolean[] named = new boolean[names];
        int[] killed = new int[16];
        for (ControlFlowGraph.BasicBlock block : blocks) {
            generated.clear();
            boolean killsAll = false;
            int killedCount = 0;
            for (int i = block.start(); i < block.end(); i++) {
                if (!known[i]) {
                    generated.clear();
                    killsAll = true;
                    continue;
                }
                if (memory != null && memory.changesFrame(i)) {
                    generated.andNot(frame);
                    for (int id : frameIds) {
                        if (!named[id]) {
                            named[id] = true;
                            if (killedCount == killed.length) {
                                killed = java.util.Arrays.copyOf(killed, killedCount * 2);
                            }
                            killed[killedCount++] = id;
                        }
                    }
                }
                for (int k = 0; k < writtenIds[i].length; k++) {
                    int id = writtenIds[i][k];
                    generated.clear(start[id], start[id + 1]);
                    generated.set(definitions[i][k]);
                    if (!named[id]) {
                        named[id] = true;
                        if (killedCount == killed.length) {
                            killed = java.util.Arrays.copyOf(killed, killedCount * 2);
                        }
                        killed[killedCount++] = id;
                    }
                }
            }
            int[] kills = java.util.Arrays.copyOf(killed, killedCount);
            for (int id : kills) {
                named[id] = false;
            }
            effects[block.index()] = new Effect(toArray(generated), kills, killsAll);
        }
        // Each read's name.
        int[][] readIds = new int[size][];
        for (int i = 0; i < size; i++) {
            if (reads[i].length == 0) {
                readIds[i] = NONE;
                continue;
            }
            readIds[i] = new int[reads[i].length];
            for (int r = 0; r < reads[i].length; r++) {
                Integer id = ids.get(reads[i][r]);
                readIds[i][r] = id == null ? -1 : id;
            }
        }
        // Results are only read, so equal ones are shared: one array per lone writer, and a
        // forward result equal to the full one is that array.
        int[][] single = new int[size][];
        // The blocks' exits, reused by the second solve.
        BitSet[] out = new BitSet[controlFlow.blocks().size()];
        for (int b = 0; b < out.length; b++) {
            out[b] = new BitSet(total);
        }
        all = solve(controlFlow, effects, known, readIds, writtenIds, definitions, start, instruction,
                memory, frame, false, total, single, null, out);
        for (BitSet exit : out) {
            exit.clear();
        }
        forward = solve(controlFlow, effects, known, readIds, writtenIds, definitions, start, instruction,
                memory, frame, true, total, single, all, out);
    }

    /** The number of a name some known instruction writes, or -1 if none does. */
    int nameId(String name) {
        Integer id = ids.get(name);
        return id == null ? -1 : id;
    }

    /** Whether instruction {@code i}'s known usage writes name {@code id}. */
    boolean writes(int i, int id) {
        for (int written : writtenIds[i]) {
            if (written == id) {
                return true;
            }
        }
        return false;
    }

    /** The writers of read {@code r} of instruction {@code i} reaching it, ascending. */
    int[] all(int i, int r) {
        return all[i][r];
    }

    /** As {@link #all}, without retreating edges: within one pass through the code. */
    int[] forward(int i, int r) {
        return forward[i][r];
    }

    // The definitions reaching a block's entry, into `into`: the union of its predecessors'
    // exits (without retreating edges if forwardOnly).
    private static void entry(ControlFlowGraph controlFlow, List<ControlFlowGraph.BasicBlock> blocks, int block,
            BitSet[] out, boolean forwardOnly, BitSet into) {
        into.clear();
        List<Integer> predecessors = blocks.get(block).predecessors();
        for (int p = 0, n = predecessors.size(); p < n; p++) {
            int predecessor = predecessors.get(p);
            if (forwardOnly && controlFlow.isRetreating(predecessor, block)) {
                continue;
            }
            into.or(out[predecessor]);
        }
    }

    // A block's effect on the definitions reaching its end: those of `kills` (or all, if
    // killsAll) are cleared, then `generated` set.
    private record Effect(int[] generated, int[] kills, boolean killsAll) {
        void apply(BitSet into, int[] start) {
            if (killsAll) {
                into.clear();
            } else {
                for (int id : kills) {
                    into.clear(start[id], start[id + 1]);
                }
            }
            for (int definition : generated) {
                into.set(definition);
            }
        }
    }

    private static int[] toArray(BitSet bits) {
        int[] result = new int[bits.cardinality()];
        int n = 0;
        for (int bit = bits.nextSetBit(0); bit >= 0; bit = bits.nextSetBit(bit + 1)) {
            result[n++] = bit;
        }
        return result.length == 0 ? NONE : result;
    }

    private static int[][][] solve(ControlFlowGraph controlFlow, Effect[] effects, boolean[] known,
            int[][] readIds, int[][] writtenIds, int[][] definitions, int[] start, int[] instruction,
            MemoryLocations memory, BitSet frame, boolean forwardOnly, int total, int[][] single, int[][][] same,
            BitSet[] out) {
        List<ControlFlowGraph.BasicBlock> blocks = controlFlow.blocks();
        int count = blocks.size();
        // Only each block's exit is kept (`out`, empty): its entry is the union of its
        // predecessors' exits, worked out again where needed. Sized for every definition up
        // front: they fill in, and growing copies the words.
        BitSet exit = new BitSet(total);
        int[] order = controlFlow.reversePostorder();
        boolean changed = true;
        while (changed) {
            changed = false;
            for (int block : order) {
                entry(controlFlow, blocks, block, out, forwardOnly, exit);
                effects[block].apply(exit, start);
                if (!exit.equals(out[block])) {
                    BitSet previous = out[block];
                    out[block] = exit;
                    exit = previous;
                    changed = true;
                }
            }
            // Without retreating edges every edge goes forward in reverse postorder (a
            // retreating edge is one that doesn't), so each block's predecessors were solved
            // before it: one pass is the fixpoint.
            if (forwardOnly) {
                break;
            }
        }
        int[][][] reaching = new int[readIds.length][][];
        BitSet state = new BitSet(total);
        int[] found = new int[16];
        for (ControlFlowGraph.BasicBlock block : blocks) {
            entry(controlFlow, blocks, block.index(), out, forwardOnly, state);
            for (int i = block.start(); i < block.end(); i++) {
                int[][] here = readIds[i].length == 0 ? NO_READS : new int[readIds[i].length][];
                for (int r = 0; r < here.length; r++) {
                    int id = readIds[i][r];
                    if (id < 0) {
                        here[r] = NONE;
                        continue;
                    }
                    int n = 0;
                    for (int d = state.nextSetBit(start[id]); d >= 0 && d < start[id + 1]; d = state.nextSetBit(d + 1)) {
                        if (n == found.length) {
                            found = java.util.Arrays.copyOf(found, n * 2);
                        }
                        found[n++] = instruction[d];
                    }
                    if (n == 0) {
                        here[r] = NONE;
                    } else if (same != null && java.util.Arrays.equals(same[i][r], 0, same[i][r].length, found, 0, n)) {
                        here[r] = same[i][r];
                    } else if (n == 1) {
                        int writer = found[0];
                        if (single[writer] == null) {
                            single[writer] = new int[] {writer};
                        }
                        here[r] = single[writer];
                    } else {
                        here[r] = java.util.Arrays.copyOf(found, n);
                    }
                }
                reaching[i] = here;
                if (!known[i]) {
                    state.clear();
                    continue;
                }
                if (memory != null && memory.changesFrame(i)) {
                    state.andNot(frame);
                }
                for (int k = 0; k < writtenIds[i].length; k++) {
                    int id = writtenIds[i][k];
                    state.clear(start[id], start[id + 1]);
                    state.set(definitions[i][k]);
                }
            }
        }
        return reaching;
    }
}
