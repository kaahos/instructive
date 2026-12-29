package instructive.analyse;

/**
 * Working buffers reused from one method's analysis to the next: their contents die with
 * the computation that fills them, so a method's analysis grows them to its size instead
 * of allocating them again (an arena, in a language without a collector). Only what is
 * computed and dropped within one call may live here, never anything a result keeps. Not
 * thread-safe: one belongs to one {@code Analysis}, or is made for one call.
 */
public final class Scratch {

    /** Empty buffers, grown as used. */
    public Scratch() {}

    private long[] blockBits = new long[0];
    private long[] bits = new long[0];

    /**
     * At least {@code length} words for one bit set per block of a solve, the first
     * {@code length} zero; valid until the next call.
     */
    long[] blockBits(int length) {
        if (blockBits.length < length) {
            blockBits = new long[Math.max(length, blockBits.length + (blockBits.length >> 1))];
        } else {
            java.util.Arrays.fill(blockBits, 0, length, 0);
        }
        return blockBits;
    }

    // Int buffers lent to builders, several at once: a stack.
    private int[][] lent = new int[8][];
    private int free;

    /** An int buffer to build in, contents undefined; {@linkplain #giveBack give it back} when done. */
    int[] borrowInts() {
        if (free == 0) {
            return new int[256];
        }
        int[] buffer = lent[--free];
        lent[free] = null;
        return buffer;
    }

    /** Returns a buffer from {@link #borrowInts}, perhaps grown, for the next builder. */
    void giveBack(int[] buffer) {
        if (free == lent.length) {
            lent = java.util.Arrays.copyOf(lent, free * 2);
        }
        lent[free++] = buffer;
    }

    /** At least {@code length} words of a working bit set, contents undefined; valid until the next call. */
    long[] bits(int length) {
        if (bits.length < length) {
            bits = new long[Math.max(length, bits.length + (bits.length >> 1))];
        }
        return bits;
    }
}
