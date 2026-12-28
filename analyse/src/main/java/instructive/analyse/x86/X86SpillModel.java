package instructive.analyse.x86;

import instructive.analyse.SpillModel;
import instructive.disassemble.Instruction;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@link SpillModel} for x86-64: {@code movd}/{@code movq} (and their VEX forms) between an
 * {@code xmm} register and a general purpose one, as C2 emits them to spill.
 */
public final class X86SpillModel implements SpillModel {
    private static final Pattern GENERAL = Pattern.compile("r[a-z0-9]+d?|e[a-z]{2}");
    private static final Pattern VECTOR = Pattern.compile("xmm[0-9]+");

    // One matcher per pattern, reset for each instruction rather than built for it: a
    // Matcher allocates its group and local arrays. An instance isn't thread-safe, then;
    // each Analysis has its own.
    private final Matcher generalMatcher = GENERAL.matcher("");
    private final Matcher vectorMatcher = VECTOR.matcher("");

    @Override
    public Optional<Direction> transfer(Instruction instruction) {
        switch (instruction.mnemonic()) {
            case "movd", "movq", "vmovd", "vmovq" -> {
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
        if (vectorMatcher.reset(first).matches() && generalMatcher.reset(second).matches()) {
            return Optional.of(Direction.TO_VECTOR);
        }
        if (generalMatcher.reset(first).matches() && vectorMatcher.reset(second).matches()) {
            return Optional.of(Direction.FROM_VECTOR);
        }
        return Optional.empty();
    }
}
