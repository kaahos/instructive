package instructive.analyse;

import java.util.Arrays;
import java.util.BitSet;

/**
 * Instructions indexed by the roots of a value they read ({@link CardRoots}'): an
 * instruction's or an invariant register's root, each with the instructions it is a root
 * for. A region is indexed once, and then each candidate looks up its root instead of
 * scanning the region's every instruction and tracing its roots.
 *
 * <p>Kept as (root, instruction) pairs packed into longs, root in the high half, sorted and
 * made distinct when first read: a root's instructions are then one ascending run, found by
 * binary search. Every pair is added before the first read.
 */
final class InstructionsByRoot {

    private long[] pairs = new long[16];
    private int size;
    private boolean sorted = true;

    void add(int root, int instruction) {
        if (size == pairs.length) {
            pairs = Arrays.copyOf(pairs, size * 2);
        }
        pairs[size++] = pair(root, instruction);
        sorted = false;
    }

    /** Where `root`'s run of instructions starts: read them with {@link #instruction} up to {@link #end}. */
    int start(int root) {
        sort();
        return lowerBound(pair(root, 0));
    }

    /** Where `root`'s run of instructions ends. */
    int end(int root) {
        sort();
        return root == Integer.MAX_VALUE ? size : lowerBound(pair(root + 1, 0));
    }

    /** The instruction of the {@code k}th pair. */
    int instruction(int k) {
        return (int) pairs[k];
    }

    /** Whether `root` is a root of any instruction. */
    boolean has(int root) {
        return start(root) < end(root);
    }

    /** The first instruction `root` is a root of, or -1. */
    int first(int root) {
        int start = start(root);
        return start < end(root) ? instruction(start) : -1;
    }

    /** Adds `root`'s instructions to `into`. */
    void addTo(int root, BitSet into) {
        for (int k = start(root), end = end(root); k < end; k++) {
            into.set(instruction(k));
        }
    }

    private static long pair(int root, int instruction) {
        return (long) root << 32 | (instruction & 0xffffffffL);
    }

    private void sort() {
        if (sorted) {
            return;
        }
        Arrays.sort(pairs, 0, size);
        int distinct = 0;
        for (int k = 0; k < size; k++) {
            if (distinct == 0 || pairs[k] != pairs[distinct - 1]) {
                pairs[distinct++] = pairs[k];
            }
        }
        size = distinct;
        sorted = true;
    }

    // The first pair at or above `key`.
    private int lowerBound(long key) {
        int low = 0;
        int high = size;
        while (low < high) {
            int middle = (low + high) >>> 1;
            if (pairs[middle] < key) {
                low = middle + 1;
            } else {
                high = middle;
            }
        }
        return low;
    }
}
