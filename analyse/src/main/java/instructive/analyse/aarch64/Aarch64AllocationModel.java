package instructive.analyse.aarch64;

import static instructive.disassemble.aarch64.Aarch64Operands.is;
import static instructive.disassemble.aarch64.Aarch64Operands.isUnsignedInteger;
import static instructive.disassemble.aarch64.Aarch64Operands.isX;
import static instructive.disassemble.aarch64.Aarch64Operands.isXOrSp;
import static instructive.disassemble.aarch64.Aarch64Operands.value;

import instructive.analyse.AllocationModel;
import instructive.disassemble.Instruction;
import instructive.disassemble.Operand;
import instructive.disassemble.Operand.Memory;
import instructive.disassemble.Operand.Register;
import instructive.disassemble.Operand.Shift;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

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

    @Override
    public Optional<Operation> describe(Instruction instruction) {
        String mnemonic = instruction.mnemonic();
        if (!instruction.hasOperandList()) {
            return Optional.empty();
        }
        int count = instruction.operandCount();
        switch (mnemonic) {
            case "ldr", "str" -> {
                // "ldr x10, [x28, #0x1c8]"
                if (count != 2 || !isX(instruction.operand(0)) || !(instruction.operand(1) instanceof Memory field)
                        || !is(field.base(), THREAD) || field.extend() != null || field.preIndexed()
                        || field.offset() != null && !isUnsignedInteger(field.offset())
                        || is(instruction.operand(0), THREAD)) {
                    return Optional.empty();
                }
                long offset = field.offset() == null ? 0 : value(field.offset());
                String value = ((Register) instruction.operand(0)).name();
                return Optional.of(mnemonic.equals("ldr") ? new ThreadLoad(offset) : new ThreadStore(offset, value));
            }
            case "add" -> {
                // "add x11, x10, #0x10", "add x11, x10, #0x1, lsl #12", "add x11, x10, x12"
                if (count >= 3 && isX(instruction.operand(0)) && isX(instruction.operand(1))) {
                    String base = ((Register) instruction.operand(1)).name();
                    Operand third = instruction.operand(2);
                    if (isUnsignedInteger(third) && (count == 3 || count == 4 && isLsl12(instruction.operand(3)))) {
                        long size = value(third) << (count == 4 ? 12 : 0);
                        return Optional.of(new Bump(List.of(base), OptionalLong.of(size)));
                    }
                    if (isX(third)) {
                        return Optional.of(new Bump(List.of(base, ((Register) third).name()), OptionalLong.empty()));
                    }
                }
                return Optional.empty();
            }
            case "mov" -> {
                return count == 2 && isXOrSp(instruction.operand(0)) && isXOrSp(instruction.operand(1))
                        ? Optional.of(new Move(((Register) instruction.operand(1)).name()))
                        : Optional.empty();
            }
            case "cmp" -> {
                return count == 2 && isXOrSp(instruction.operand(0)) && isXOrSp(instruction.operand(1))
                        ? Optional.of(new Compare(List.of(((Register) instruction.operand(0)).name(),
                                ((Register) instruction.operand(1)).name()), OptionalLong.empty()))
                        : Optional.empty();
            }
            default -> {
                return Optional.empty();
            }
        }
    }

    private static boolean isLsl12(Operand operand) {
        return operand instanceof Shift shift && shift.operation().equals("lsl") && shift.amount() != null
                && shift.amount().value() == 12;
    }
}
