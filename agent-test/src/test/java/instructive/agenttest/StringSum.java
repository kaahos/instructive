package instructive.agenttest;

import java.util.function.IntSupplier;

/**
 * Sums the chars of a string, or of a string builder, for {@link StringSumTest}, which
 * loads a copy of this class per length so each is compiled and profiled on its own.
 * {@code testString} and {@code testStringBuilder} are kept out of line
 * ({@code -XX:CompileCommand=dontinline}), so each is a compiled method of its own.
 */
public final class StringSum implements IntSupplier {
    private final String string;
    private final StringBuilder stringBuilder;

    /** Sums {@code string}'s chars, or with {@code builder}, a builder holding them. */
    public StringSum(String string, boolean builder) {
        this.string = builder ? null : string;
        this.stringBuilder = builder ? new StringBuilder(string) : null;
    }

    public int testString() {
        String sequence = this.string;
        int sum = 0;
        for (int i = 0, j = sequence.length(); i < j; ++i) {
            sum += sequence.charAt(i);
        }
        return sum;
    }

    public int testStringBuilder() {
        StringBuilder sequence = this.stringBuilder;
        int sum = 0;
        for (int i = 0, j = sequence.length(); i < j; ++i) {
            sum += sequence.charAt(i);
        }
        return sum;
    }

    @Override
    public int getAsInt() {
        return string != null ? testString() : testStringBuilder();
    }
}
