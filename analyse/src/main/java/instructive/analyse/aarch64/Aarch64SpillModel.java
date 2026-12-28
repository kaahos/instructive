package instructive.analyse.aarch64;

import instructive.analyse.SpillModel;
import instructive.disassemble.Instruction;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * {@link SpillModel} for AArch64: {@code fmov} between a {@code d}/{@code s}/{@code h}
 * register (or the upper half, {@code v.d[1]}) and an {@code x}/{@code w} register, and lane
 * moves ({@code mov v.d[0], x}, an {@code ins}; {@code mov x, v.d[0]}, a {@code umov}).
 */
public final class Aarch64SpillModel implements SpillModel {
    static final Pattern GENERAL = Pattern.compile("[xw]([0-9]|[12][0-9]|30)");
    static final Pattern VECTOR = Pattern.compile("[dsh][0-9]+|v[0-9]+\\.[bhsd]\\[[0-9]+\\]");

    @Override
    public Optional<Direction> transfer(Instruction instruction) {
        switch (instruction.mnemonic()) {
            case "fmov", "mov", "ins", "umov" -> {
            }
            default -> {
                return Optional.empty();
            }
        }
        // Two operands: split(", ") would, for a separator of two characters, compile a
        // pattern and build a matcher on every call.
        String text = instruction.operands();
        while (text.endsWith(", ")) {
            // split drops trailing empty strings.
            text = text.substring(0, text.length() - 2);
        }
        int comma = text.indexOf(", ");
        if (comma < 0 || text.indexOf(", ", comma + 2) >= 0) {
            return Optional.empty();
        }
        String first = text.substring(0, comma);
        String second = text.substring(comma + 2);
        if (isVector(first) && isGeneral(second)) {
            return Optional.of(Direction.TO_VECTOR);
        }
        if (isGeneral(first) && isVector(second)) {
            return Optional.of(Direction.FROM_VECTOR);
        }
        return Optional.empty();
    }

    // [xw]([0-9]|[12][0-9]|30), by hand: every move is tried.
    static boolean isGeneral(String operand) {
        int length = operand.length();
        if (length < 2 || length > 3 || operand.charAt(0) != 'x' && operand.charAt(0) != 'w') {
            return false;
        }
        int end = digits(operand, 1);
        if (end != length) {
            return false;
        }
        return length == 2 || operand.charAt(1) == '1' || operand.charAt(1) == '2'
                || operand.charAt(1) == '3' && operand.charAt(2) == '0';
    }

    // [dsh][0-9]+|v[0-9]+\.[bhsd]\[[0-9]+\], by hand.
    static boolean isVector(String operand) {
        int length = operand.length();
        if (length < 2) {
            return false;
        }
        char first = operand.charAt(0);
        if (first == 'd' || first == 's' || first == 'h') {
            return digits(operand, 1) == length && length > 1;
        }
        if (first != 'v') {
            return false;
        }
        int dot = digits(operand, 1);
        if (dot == 1 || dot + 4 > length || operand.charAt(dot) != '.' || "bhsd".indexOf(operand.charAt(dot + 1)) < 0
                || operand.charAt(dot + 2) != '[') {
            return false;
        }
        int close = digits(operand, dot + 3);
        return close > dot + 3 && close == length - 1 && operand.charAt(close) == ']';
    }

    private static int digits(String text, int from) {
        int i = from;
        while (i < text.length() && text.charAt(i) >= '0' && text.charAt(i) <= '9') {
            i++;
        }
        return i;
    }
}
