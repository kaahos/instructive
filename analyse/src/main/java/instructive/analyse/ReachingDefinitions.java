package instructive.analyse;

import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.ToIntFunction;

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
    // Each name's number (-1 for a name with none); each instruction's written names.
    private final ToIntFunction<String> ids;
    private final int[][] writtenIds;

    /**
     * Solves for {@code reads[i]} at each instruction {@code i}, given what each writes
     * ({@code writes[i]}, distinct) and whether its usage is {@code known}.
     */
    static ReachingDefinitions ofNames(ControlFlowGraph controlFlow, boolean[] known, String[][] reads,
            String[][] writes, MemoryLocations memory) {
        int size = reads.length;
        // Each name written by a known instruction, numbered as met.
        Map<String, Integer> ids = new HashMap<>();
        int[][] writtenIds = new int[size][];
        for (int i = 0; i < size; i++) {
            if (!known[i] || writes[i].length == 0) {
                writtenIds[i] = NONE;
                continue;
            }
            int[] written = new int[writes[i].length];
            for (int k = 0; k < written.length; k++) {
                Integer id = ids.get(writes[i][k]);
                if (id == null) {
                    id = ids.size();
                    ids.put(writes[i][k], id);
                }
                written[k] = id;
            }
            writtenIds[i] = written;
        }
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
        // Moving the stack pointer kills the frame's definitions but leaves, for
        // instance, a field stored before a call visible to a load after it: the frame's
        // names.
        int[] frameIds = NONE;
        if (memory != null) {
            int[] found = new int[ids.size()];
            int n = 0;
            for (Map.Entry<String, Integer> entry : ids.entrySet()) {
                if (MemoryLocations.outsideSlot(entry.getKey())) {
                    found[n++] = entry.getValue();
                }
            }
            frameIds = n == 0 ? NONE : java.util.Arrays.copyOf(found, n);
        }
        return new ReachingDefinitions(controlFlow, known, readIds, writtenIds, ids.size(), name -> {
            Integer id = ids.get(name);
            return id == null ? -1 : id;
        }, memory, frameIds);
    }

    /**
     * Solves for names numbered from 0 to {@code names - 1}: {@code readIds[i]} at each
     * instruction {@code i} (-1 for a name nothing writes), given the names each writes
     * ({@code writtenIds[i]}, distinct; ignored where its usage isn't {@code known}), with
     * {@code ids} giving a name's number. The arrays are kept: callers mustn't change them.
     */
    ReachingDefinitions(ControlFlowGraph controlFlow, boolean[] known, int[][] readIds, int[][] writtenIds, int names,
            ToIntFunction<String> ids) {
        this(controlFlow, known, readIds, writtenIds, names, ids, null, NONE);
    }

    /**
     * As {@link #ReachingDefinitions(ControlFlowGraph, boolean[], int[][], int[][], int, ToIntFunction)},
     * where an instruction that changes the frame ({@code memory}, if not null) kills the
     * definitions of the frame's names ({@code frameIds}).
     */
    private ReachingDefinitions(ControlFlowGraph controlFlow, boolean[] known, int[][] readIds, int[][] writtenIds,
            int names, ToIntFunction<String> ids, MemoryLocations memory, int[] frameIds) {
        int size = readIds.length;
        this.ids = ids;
        // How many definitions each name has.
        int[] counts = new int[names];
        for (int i = 0; i < size; i++) {
            if (!known[i]) {
                writtenIds[i] = NONE;
                continue;
            }
            for (int id : writtenIds[i]) {
                counts[id]++;
            }
        }
        this.writtenIds = writtenIds;
        int[] start = new int[names + 1];
        for (int n = 0; n < names; n++) {
            start[n + 1] = start[n] + counts[n];
        }
        int total = start[names];
        // Each definition's instruction; each instruction's definitions.
        int[] instruction = new int[total];
        int[][] definitions = new int[size][];
        int[] next = java.util.Arrays.copyOf(start, names);
        for (int i = 0; i < size; i++) {
            if (writtenIds[i].length == 0) {
                definitions[i] = NONE;
                continue;
            }
            definitions[i] = new int[writtenIds[i].length];
            for (int k = 0; k < writtenIds[i].length; k++) {
                int definition = next[writtenIds[i][k]]++;
                instruction[definition] = i;
                definitions[i][k] = definition;
            }
        }
        // Each block's effect: the definitions it generates, and the names whose definitions
        // it kills (all of them after an instruction of unknown usage). Kept as lists, not as
        // sets as wide as every definition: a block writes a few names.
        List<ControlFlowGraph.BasicBlock> blocks = controlFlow.blocks();
        Effect[] effects = new Effect[blocks.size()];
        // Per name: its last definition in the block, valid while generatedStamp is the
        // stamp (moved on at the block and at each instruction of unknown usage).
        int[] lastDefinition = new int[names];
        int[] generatedStamp = new int[names];
        int stamp = 0;
        boolean[] named = new boolean[names];
        int[] killed = new int[16];
        for (ControlFlowGraph.BasicBlock block : blocks) {
            stamp++;
            boolean killsAll = false;
            int killedCount = 0;
            for (int i = block.start(); i < block.end(); i++) {
                if (!known[i]) {
                    stamp++;
                    killsAll = true;
                    continue;
                }
                if (memory != null && memory.changesFrame(i)) {
                    // The frame's names are killed, and what the block wrote to them before
                    // isn't generated (stamps start at 1).
                    for (int id : frameIds) {
                        generatedStamp[id] = 0;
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
                    lastDefinition[id] = definitions[i][k];
                    generatedStamp[id] = stamp;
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
            int generatedCount = 0;
            for (int id : kills) {
                named[id] = false;
                if (generatedStamp[id] == stamp) {
                    generatedCount++;
                }
            }
            // The last definition of each name written since the last unknown instruction.
            int[] generated = generatedCount == 0 ? NONE : new int[generatedCount];
            int g = 0;
            for (int id : kills) {
                if (generatedStamp[id] == stamp) {
                    generated[g++] = lastDefinition[id];
                }
            }
            effects[block.index()] = new Effect(generated, kills, killsAll);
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
                memory, frameIds, false, total, single, null, out);
        for (BitSet exit : out) {
            exit.clear();
        }
        forward = solve(controlFlow, effects, known, readIds, writtenIds, definitions, start, instruction,
                memory, frameIds, true, total, single, all, out);
    }

    /** The number of a name some known instruction writes, or -1 if none does. */
    int nameId(String name) {
        return ids.applyAsInt(name);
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

    // The one-writer array for `writer`, shared.
    private static int[] single(int[][] single, int writer) {
        int[] writers = single[writer];
        if (writers == null) {
            writers = single[writer] = new int[] {writer};
        }
        return writers;
    }

    private static int[][][] solve(ControlFlowGraph controlFlow, Effect[] effects, boolean[] known,
            int[][] readIds, int[][] writtenIds, int[][] definitions, int[] start, int[] instruction,
            MemoryLocations memory, int[] frameIds, boolean forwardOnly, int total, int[][] single, int[][][] same,
            BitSet[] out) {
        List<ControlFlowGraph.BasicBlock> blocks = controlFlow.blocks();
        int count = blocks.size();
        // Only each block's exit is kept (`out`, empty): its entry is the union of its
        // predecessors' exits, worked out again where needed. Sized for every definition up
        // front: they fill in, and growing copies the words.
        BitSet exit = new BitSet(total);
        int[] order = controlFlow.reversePostorder();
        // A block is evaluated again only when a predecessor's exit changed: the same
        // fixpoint as passes over every block, without the passes that confirm it.
        boolean[] dirty = new boolean[count];
        java.util.Arrays.fill(dirty, true);
        boolean changed = true;
        while (changed) {
            changed = false;
            for (int block : order) {
                if (!dirty[block]) {
                    continue;
                }
                dirty[block] = false;
                entry(controlFlow, blocks, block, out, forwardOnly, exit);
                effects[block].apply(exit, start);
                if (!exit.equals(out[block])) {
                    BitSet previous = out[block];
                    out[block] = exit;
                    exit = previous;
                    changed = true;
                    List<Integer> successors = blocks.get(block).successors();
                    for (int s = 0, n = successors.size(); s < n; s++) {
                        dirty[successors.get(s)] = true;
                    }
                }
            }
            // Without retreating edges every edge goes forward in reverse postorder (a
            // retreating edge is one that doesn't), so each block's predecessors were solved
            // before it: one pass is the fixpoint.
            if (forwardOnly) {
                break;
            }
        }
        // Each read's writers. Within a block, a read of a name the block has written has
        // the last of those writes as its one writer, and after an instruction of unknown
        // usage a name not written since has none; only reads before those need the
        // definitions reaching the block's entry, worked out once per block if any read
        // needs them, and scanned once per name.
        int names = start.length - 1;
        int[][][] reaching = new int[readIds.length][][];
        BitSet state = new BitSet(total);
        int[] found = new int[16];
        // Per name: its last definition in the block, valid while lastStamp is the stamp;
        // its writers at the block's entry, valid while scanStamp is the block's.
        int[] lastDefinition = new int[names];
        int[] lastStamp = new int[names];
        int[] scanStamp = new int[names];
        int[][] scanned = new int[names][];
        // Per frame name: the block's stamp once a change of frame in it has killed the
        // name's definitions, so a read of it after has none until the block writes it.
        int[] frameKilled = new int[names];
        int stamp = 0;
        for (ControlFlowGraph.BasicBlock block : blocks) {
            int blockStamp = ++stamp;
            boolean entryKnown = false;
            boolean killedAll = false;
            for (int i = block.start(); i < block.end(); i++) {
                int[][] here = readIds[i].length == 0 ? NO_READS : new int[readIds[i].length][];
                for (int r = 0; r < here.length; r++) {
                    int id = readIds[i][r];
                    if (id < 0 || start[id] == start[id + 1]) {
                        // Nothing writes it (numbers are shared beyond this code).
                        here[r] = NONE;
                    } else if (lastStamp[id] == stamp) {
                        here[r] = single(single, instruction[lastDefinition[id]]);
                    } else if (killedAll || frameKilled[id] == blockStamp) {
                        here[r] = NONE;
                    } else if (scanStamp[id] == blockStamp) {
                        here[r] = scanned[id];
                    } else {
                        if (!entryKnown) {
                            entry(controlFlow, blocks, block.index(), out, forwardOnly, state);
                            entryKnown = true;
                        }
                        int n = 0;
                        for (int d = state.nextSetBit(start[id]); d >= 0 && d < start[id + 1]; d = state.nextSetBit(d + 1)) {
                            if (n == found.length) {
                                found = java.util.Arrays.copyOf(found, n * 2);
                            }
                            found[n++] = instruction[d];
                        }
                        int[] writers;
                        if (n == 0) {
                            writers = NONE;
                        } else if (n == 1) {
                            writers = single(single, found[0]);
                        } else if (same != null && java.util.Arrays.equals(same[i][r], 0, same[i][r].length, found, 0, n)) {
                            writers = same[i][r];
                        } else {
                            writers = java.util.Arrays.copyOf(found, n);
                        }
                        here[r] = writers;
                        scanned[id] = writers;
                        scanStamp[id] = blockStamp;
                    }
                }
                reaching[i] = here;
                if (!known[i]) {
                    // Every definition is killed: nothing written before reaches past here.
                    killedAll = true;
                    stamp++;
                    continue;
                }
                if (memory != null && memory.changesFrame(i)) {
                    for (int id : frameIds) {
                        lastStamp[id] = 0;
                        frameKilled[id] = blockStamp;
                    }
                }
                for (int k = 0; k < writtenIds[i].length; k++) {
                    int id = writtenIds[i][k];
                    lastDefinition[id] = definitions[i][k];
                    lastStamp[id] = stamp;
                }
            }
        }
        return reaching;
    }
}
