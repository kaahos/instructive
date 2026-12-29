package instructive.analyse;

import instructive.disassemble.RegisterUsage;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Dense numbers for register names, from 0 in the order they're met, so the graphs and the
 * schedule index arrays by register instead of hashing and comparing names. A register
 * model's names are a fixed set per architecture (canonical: {@code x0}..{@code x30},
 * {@code sp}, {@code v0}.., {@code rax}..), so a numbering shared by every method of an
 * analysis stays small. Not thread-safe: belongs to one {@code Analysis}'s encoding cache, or
 * to one method's {@link CachingRegisterModel}.
 */
final class RegisterNumbers {

    private final Map<String, Integer> numbers = new HashMap<>();
    private final List<String> names = new ArrayList<>();

    /** The number of {@code name}, assigned if it has none. */
    int number(String name) {
        Integer number = numbers.get(name);
        if (number == null) {
            number = names.size();
            numbers.put(name, number);
            names.add(name);
        }
        return number;
    }

    /** The number of {@code name}, or -1 if it has none. */
    int find(String name) {
        Integer number = numbers.get(name);
        return number == null ? -1 : number;
    }

    /** How many names are numbered: every number is less. */
    int size() {
        return names.size();
    }

    /** An instruction's usage, numbered. */
    Numbered numbered(RegisterUsage usage, String stackPointer) {
        int[] reads = numbers(usage.reads());
        String[] sortedNames = usage.reads().toArray(NO_NAMES);
        int[] sorted = new int[sortedNames.length];
        if (sortedNames.length > 1) {
            Arrays.sort(sortedNames);
        }
        for (int r = 0; r < sortedNames.length; r++) {
            sorted[r] = number(sortedNames[r]);
        }
        int[] writes = numbers(usage.writes());
        int stack = stackPointer == null ? -1 : find(stackPointer);
        int[] writesWithoutStackPointer = writes;
        for (int k = 0; k < writes.length; k++) {
            if (writes[k] == stack) {
                writesWithoutStackPointer = new int[writes.length - 1];
                System.arraycopy(writes, 0, writesWithoutStackPointer, 0, k);
                System.arraycopy(writes, k + 1, writesWithoutStackPointer, k, writes.length - k - 1);
                break;
            }
        }
        return new Numbered(reads, sortedNames.length == 0 ? NO_NAMES : sortedNames, sorted, writes,
                writesWithoutStackPointer, numbers(usage.stored()));
    }

    private int[] numbers(Set<String> names) {
        if (names.isEmpty()) {
            return NO_NUMBERS;
        }
        int[] result = new int[names.size()];
        int k = 0;
        for (String name : names) {
            result[k++] = number(name);
        }
        return result;
    }

    private static final int[] NO_NUMBERS = {};
    private static final String[] NO_NAMES = {};

    /**
     * An instruction's registers by number. Shared between methods: never changed.
     *
     * @param reads the registers read, in the usage's order
     * @param sortedReadNames the registers read, sorted by name
     * @param sortedReads their numbers, in that order
     * @param writes the registers written, in the usage's order
     * @param writesWithoutStackPointer the same without the stack pointer
     * @param stored the registers whose values a store stores
     */
    record Numbered(int[] reads, String[] sortedReadNames, int[] sortedReads, int[] writes,
            int[] writesWithoutStackPointer, int[] stored) {

        boolean stores(int number) {
            for (int s : stored) {
                if (s == number) {
                    return true;
                }
            }
            return false;
        }
    }
}
