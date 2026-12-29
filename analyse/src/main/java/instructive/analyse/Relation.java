package instructive.analyse;

import java.util.Arrays;

/**
 * A list of ints for each index from 0 to {@link #size()} - 1, in compressed sparse row form:
 * every row's values in one array, row {@code i} at positions {@link #start}{@code (i)} to
 * {@link #end}{@code (i)}. One relation of a method's instructions (each one's writers, or
 * its users) is two arrays, not an array per instruction. Immutable once built; rows are
 * ascending and distinct where the builder was given them so.
 *
 * <p>Iterate a row as {@code for (int k = r.start(i), e = r.end(i); k < e; k++) r.value(k)}.
 */
final class Relation {

    private static final int[] NO_VALUES = {};

    private final int[] offsets;
    private final int[] values;

    private Relation(int[] offsets, int[] values) {
        this.offsets = offsets;
        this.values = values;
    }

    /** {@code size} empty rows. */
    static Relation empty(int size) {
        return new Relation(new int[size + 1], NO_VALUES);
    }

    /** How many rows. */
    int size() {
        return offsets.length - 1;
    }

    /** Where row {@code i}'s values start. */
    int start(int i) {
        return offsets[i];
    }

    /** Where row {@code i}'s values end, exclusive. */
    int end(int i) {
        return offsets[i + 1];
    }

    /** The value at position {@code k}, of whichever row holds it. */
    int value(int k) {
        return values[k];
    }

    /** Whether row {@code i}, which must be ascending, holds {@code value}. */
    boolean contains(int i, int value) {
        return Arrays.binarySearch(values, offsets[i], offsets[i + 1], value) >= 0;
    }

    /** A copy of row {@code i}. */
    int[] row(int i) {
        return offsets[i] == offsets[i + 1] ? NO_VALUES : Arrays.copyOfRange(values, offsets[i], offsets[i + 1]);
    }

    /**
     * The relation the other way round: row {@code v} of the result holds every {@code i}
     * whose row holds {@code v}, ascending; {@code size} rows ({@code v} must be below it).
     */
    Relation inverse(int size) {
        int[] counts = new int[size + 1];
        for (int k = 0, n = offsets[offsets.length - 1]; k < n; k++) {
            counts[values[k] + 1]++;
        }
        for (int v = 0; v < size; v++) {
            counts[v + 1] += counts[v];
        }
        int[] inverted = new int[counts[size]];
        int[] next = Arrays.copyOf(counts, size);
        for (int i = 0; i < offsets.length - 1; i++) {
            for (int k = offsets[i]; k < offsets[i + 1]; k++) {
                inverted[next[values[k]]++] = i;
            }
        }
        return new Relation(counts, inverted);
    }

    /** Builds a relation row by row: {@link #add} a row's values, then {@link #endRow}. */
    static final class Builder {
        private final int[] offsets;
        private int[] values;
        private int rows;
        private int count;
        // Where the values buffer came from, to go back to when built.
        private final Scratch scratch;

        /** For {@code size} rows, building in a buffer borrowed from {@code scratch} until {@link #build}. */
        Builder(int size, Scratch scratch) {
            offsets = new int[size + 1];
            values = scratch.borrowInts();
            this.scratch = scratch;
        }

        void add(int value) {
            if (count == values.length) {
                values = Arrays.copyOf(values, count * 2);
            }
            values[count++] = value;
        }

        /** How many values have been added, in every row: a position for {@link #repeat}. */
        int position() {
            return count;
        }

        /** Adds again the values added at positions {@code from} to {@code to}. */
        void repeat(int from, int to) {
            int n = to - from;
            if (count + n > values.length) {
                values = Arrays.copyOf(values, Math.max(count + n, count * 2));
            }
            System.arraycopy(values, from, values, count, n);
            count += n;
        }

        /** Sorts the current row and drops repeated values. */
        void sortRow() {
            int from = offsets[rows];
            if (count - from < 2) {
                return;
            }
            Arrays.sort(values, from, count);
            int n = from + 1;
            for (int k = from + 1; k < count; k++) {
                if (values[k] != values[n - 1]) {
                    values[n++] = values[k];
                }
            }
            count = n;
        }

        /** Ends the current row; the next value starts the next. */
        void endRow() {
            offsets[++rows] = count;
        }

        /** The relation, once every row has ended. */
        Relation build() {
            if (rows != offsets.length - 1) {
                throw new IllegalStateException(rows + " of " + (offsets.length - 1) + " rows built");
            }
            Relation built = new Relation(offsets, count == 0 ? NO_VALUES : Arrays.copyOf(values, count));
            scratch.giveBack(values);
            values = null;
            return built;
        }
    }
}
