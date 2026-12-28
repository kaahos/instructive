package instructive.analyse.aarch64;

import instructive.analyse.CardMarkModel;
import instructive.disassemble.Instruction;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@link CardMarkModel} for AArch64, over {@link instructive.disassemble.aarch64.Aarch64Disassembler}'s
 * text. C2's card mark is:
 * <pre>
 * str w15, [x14]              // the reference store
 * lsr x11, x14, #9            // the card's index
 * strb wzr, [x6, x11, lsl #0] // dirty it: x6 holds the card table's base
 * </pre>
 * or, with {@code -XX:+UseCondCardMark}:
 * <pre>
 * lsr x13, x14, #9
 * add x13, x7, x13
 * ldrsb w15, [x13]
 * cbz w15, done               // already dirty
 * strb wzr, [x13]
 * </pre>
 */
public final class Aarch64CardMarkModel implements CardMarkModel {

    private static final Pattern SHIFT = Pattern.compile("x\\d+, (x\\d+), #(\\d+)");
    private static final Pattern MEMORY = Pattern.compile("\\[(x\\d+|sp)(?:, (x\\d+)(?:, lsl #0)?|, #(?:0x[0-9a-f]+|\\d+))?\\]");
    private static final Pattern MOVE = Pattern.compile("x\\d+, (x\\d+)");
    private static final Pattern XOR = Pattern.compile("x\\d+, (x\\d+), (x\\d+)");
    private static final Pattern COMPARE = Pattern.compile("[wx](\\d+), #(0x[0-9a-f]+|\\d+)");
    private static final Pattern ADD = Pattern.compile("x\\d+, (x\\d+), (x\\d+|#(?:0x[0-9a-f]+|\\d+))");

    // One matcher per pattern, reset for each instruction rather than built for it: a
    // Matcher allocates its group and local arrays. An instance isn't thread-safe, then;
    // each Analysis has its own.
    private final Matcher shiftMatcher = SHIFT.matcher("");
    private final Matcher memoryMatcher = MEMORY.matcher("");
    private final Matcher moveMatcher = MOVE.matcher("");
    private final Matcher xorMatcher = XOR.matcher("");
    private final Matcher compareMatcher = COMPARE.matcher("");
    private final Matcher addMatcher = ADD.matcher("");

    @Override
    public Optional<Operation> describe(Instruction instruction) {
        String mnemonic = instruction.mnemonic();
        String operands = instruction.operands();
        switch (mnemonic) {
            case "lsr" -> {
                Matcher shift = shiftMatcher.reset(operands);
                if (shift.matches()) {
                    int amount = Integer.parseInt(shift.group(2));
                    if (amount >= 7 && amount <= 10) {
                        return Optional.of(new CardIndex(shift.group(1), amount));
                    }
                    if (amount >= 20 && amount <= 29) {
                        return Optional.of(new RegionShift(shift.group(1), amount));
                    }
                }
                return Optional.empty();
            }
            case "strb", "sturb" -> {
                if (!operands.startsWith("wzr, ")) {
                    return Optional.empty();
                }
                List<String> address = address(operands.substring("wzr, ".length()));
                return address.isEmpty() ? Optional.empty() : Optional.of(new CardStore(address));
            }
            case "ldrb", "ldrsb", "ldurb", "ldursb" -> {
                int comma = operands.indexOf(", ");
                List<String> address = comma < 0 ? List.of() : address(operands.substring(comma + 2));
                return address.isEmpty() ? Optional.empty() : Optional.of(new CardCheck(address, OptionalLong.empty()));
            }
            case "eor" -> {
                Matcher xor = xorMatcher.reset(operands);
                return xor.matches() ? Optional.of(new Xor(List.of(xor.group(1), xor.group(2)))) : Optional.empty();
            }
            case "dmb" -> {
                return operands.equals("ish") || operands.equals("sy") ? Optional.of(new Fence()) : Optional.empty();
            }
            case "cmp" -> {
                Matcher compare = compareMatcher.reset(operands);
                return compare.matches()
                        ? Optional.of(new Compare("x" + compare.group(1), Long.decode(compare.group(2))))
                        : Optional.empty();
            }
            case "add" -> {
                Matcher add = addMatcher.reset(operands);
                if (!add.matches()) {
                    return Optional.empty();
                }
                List<String> sources = new ArrayList<>(List.of(add.group(1)));
                if (add.group(2).startsWith("x")) {
                    sources.add(add.group(2));
                }
                return Optional.of(new Add(sources));
            }
            case "mov" -> {
                Matcher move = moveMatcher.reset(operands);
                return move.matches() ? Optional.of(new Move(move.group(1))) : Optional.empty();
            }
            default -> {
                return Optional.empty();
            }
        }
    }

    // The registers of a memory operand: "[x6, x11, lsl #0]", "[x13]", "[x13, #0x8]".
    private List<String> address(String operand) {
        Matcher memory = memoryMatcher.reset(operand);
        if (!memory.matches() || memory.group(1).equals("sp")) {
            return List.of();
        }
        List<String> registers = new ArrayList<>(List.of(memory.group(1)));
        if (memory.group(2) != null) {
            registers.add(memory.group(2));
        }
        return registers;
    }
}
