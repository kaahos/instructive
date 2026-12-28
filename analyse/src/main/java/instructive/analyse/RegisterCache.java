package instructive.analyse;

import java.util.Arrays;
import java.util.function.Function;

/**
 * Values memoised per (instruction, register): an instruction reads a few registers, so each
 * instruction's entries are a short array of register and value pairs searched in order,
 * rather than a map per instruction keyed by boxed indexes.
 */
final class RegisterCache<V> {
    private static final Object[] EMPTY = {};

    private Object[][] entries = new Object[16][];

    /** The value for {@code register} at {@code index}, computed by {@code compute} once. */
    @SuppressWarnings("unchecked")
    V get(int index, String register, Function<String, V> compute) {
        if (index >= entries.length) {
            entries = Arrays.copyOf(entries, Math.max(entries.length * 2, index + 1));
        }
        Object[] pairs = entries[index];
        if (pairs == null) {
            pairs = EMPTY;
        }
        for (int i = 0; i < pairs.length; i += 2) {
            if (pairs[i].equals(register)) {
                return (V) pairs[i + 1];
            }
        }
        V value = compute.apply(register);
        // Read again: computing may have added entries for this index (a recursive walk).
        pairs = entries[index] == null ? EMPTY : entries[index];
        Object[] grown = Arrays.copyOf(pairs, pairs.length + 2);
        grown[pairs.length] = register;
        grown[pairs.length + 1] = value;
        entries[index] = grown;
        return value;
    }
}
