package instructive.analyse.aarch64;

import instructive.analyse.AllocationModel;
import instructive.disassemble.Instruction;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@link AllocationModel} for AArch64, over {@link instructive.disassemble.aarch64.Aarch64Disassembler}'s
 * text. HotSpot keeps the current thread in {@code x28}. C2's TLAB allocation is:
 * <pre>
 * ldr x0, [x28, #0x1c8]      // the TLAB's top
 * ldr x12, [x28, #0x1d8]     // its end
 * add x13, x0, #0x10         // plus the object's size
 * cmp x13, x12
 * b.hs slow
 * str x13, [x28, #0x1c8]     // the new top
 * </pre>
 * with the offsets varying by JDK.
 */
public final class Aarch64AllocationModel implements AllocationModel {

    private static final String THREAD = "x28";

    private static final Pattern THREAD_FIELD = Pattern.compile("(x\\d+), \\[x28(?:, #(0x[0-9a-f]+|\\d+))?\\]");
    private static final Pattern ADD_IMMEDIATE = Pattern.compile("(x\\d+), (x\\d+), #(0x[0-9a-f]+|\\d+)(, lsl #12)?");
    private static final Pattern ADD_REGISTER = Pattern.compile("(x\\d+), (x\\d+), (x\\d+)(?:, .*)?");
    private static final Pattern TWO_REGISTERS = Pattern.compile("(x\\d+|sp), (x\\d+|sp)");

    // One matcher per pattern, reset for each instruction rather than built for it: a
    // Matcher allocates its group and local arrays. An instance isn't thread-safe, then;
    // each Analysis has its own.
    private final Matcher threadFieldMatcher = THREAD_FIELD.matcher("");
    private final Matcher addImmediateMatcher = ADD_IMMEDIATE.matcher("");
    private final Matcher addRegisterMatcher = ADD_REGISTER.matcher("");
    private final Matcher twoRegistersMatcher = TWO_REGISTERS.matcher("");

    @Override
    public Optional<Operation> describe(Instruction instruction) {
        String mnemonic = instruction.mnemonic();
        String operands = instruction.operands();
        switch (mnemonic) {
            case "ldr", "str" -> {
                if (!operands.contains("[x28")) {
                    return Optional.empty();
                }
                Matcher field = threadFieldMatcher.reset(operands);
                if (!field.matches() || field.group(1).equals(THREAD)) {
                    return Optional.empty();
                }
                long offset = field.group(2) == null ? 0 : Long.decode(field.group(2));
                return Optional.of(mnemonic.equals("ldr") ? new ThreadLoad(offset) : new ThreadStore(offset, field.group(1)));
            }
            case "add" -> {
                Matcher immediate = addImmediateMatcher.reset(operands);
                if (immediate.matches()) {
                    long size = Long.decode(immediate.group(3)) << (immediate.group(4) == null ? 0 : 12);
                    return Optional.of(new Bump(List.of(immediate.group(2)), OptionalLong.of(size)));
                }
                Matcher register = addRegisterMatcher.reset(operands);
                if (register.matches()) {
                    return Optional.of(new Bump(List.of(register.group(2), register.group(3)), OptionalLong.empty()));
                }
                return Optional.empty();
            }
            case "mov" -> {
                Matcher registers = twoRegistersMatcher.reset(operands);
                return registers.matches() ? Optional.of(new Move(registers.group(2))) : Optional.empty();
            }
            case "cmp" -> {
                Matcher registers = twoRegistersMatcher.reset(operands);
                return registers.matches()
                        ? Optional.of(new Compare(List.of(registers.group(1), registers.group(2)), OptionalLong.empty()))
                        : Optional.empty();
            }
            default -> {
                return Optional.empty();
            }
        }
    }
}
