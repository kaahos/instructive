package instructive.analyse.aarch64;

import static instructive.disassemble.aarch64.Aarch64Operands.isGeneral;
import static instructive.disassemble.aarch64.Aarch64Operands.isInteger;
import static instructive.disassemble.aarch64.Aarch64Operands.isUnsignedInteger;
import static instructive.disassemble.aarch64.Aarch64Operands.isX;
import static instructive.disassemble.aarch64.Aarch64Operands.value;

import instructive.analyse.CallTargetModel;
import instructive.disassemble.Instruction;
import instructive.disassemble.InstructionKind;
import instructive.disassemble.Operand;
import instructive.disassemble.Operand.Immediate;
import instructive.disassemble.Operand.Label;
import instructive.disassemble.Operand.Register;
import instructive.disassemble.Operand.Shift;
import java.util.List;
import java.util.OptionalLong;

/**
 * {@link CallTargetModel} for AArch64, over {@link instructive.disassemble.aarch64.Aarch64Disassembler}'s
 * text: {@code bl} says where it goes; {@code blr xN} goes where the instructions before it
 * put in {@code xN}, built 16 bits at a time ({@code mov xN, #imm} then
 * {@code movk xN, #imm, lsl #s}) or as a page and an offset ({@code adrp xN, page} then
 * {@code add xN, xN, #imm}).
 */
public final class Aarch64CallTargetModel implements CallTargetModel {

    @Override
    public OptionalLong target(List<Instruction> code, int start, int index) {
        Instruction call = code.get(index);
        if (call.kind() == InstructionKind.CALL) {
            return call.branchTarget();
        }
        if (call.kind() != InstructionKind.INDIRECT_CALL || !call.mnemonic().equals("blr") || !call.hasOperandList()
                || call.operandCount() != 1 || !isX(call.operand(0))) {
            return OptionalLong.empty();
        }
        int target = ((Register) call.operand(0)).number();
        // Bits set by movk, applied over the base once it is found.
        long kept = 0;
        long keptMask = 0;
        long add = 0;
        for (int i = index - 1; i >= Math.max(start, index - SEARCH); i--) {
            Instruction instruction = code.get(i);
            if (instruction.kind().isControlFlow()) {
                break;
            }
            if (!instruction.hasOperandList()) {
                continue;
            }
            int count = instruction.operandCount();
            switch (instruction.mnemonic()) {
                case "movk" -> {
                    // "movk x8, #0x1234, lsl #16"
                    if ((count == 2 || count == 3 && isDecimalLsl(instruction.operand(2))) && isXNumber(instruction.operand(0), target)
                            && isUnsignedInteger(instruction.operand(1))) {
                        int shift = count == 2 ? 0 : (int) ((Shift) instruction.operand(2)).amount().value();
                        long mask = 0xFFFFL << shift;
                        if ((keptMask & mask) == 0) {
                            kept |= (value(instruction.operand(1)) << shift) & mask;
                            keptMask |= mask;
                        }
                        continue;
                    }
                }
                case "mov", "movz", "movn" -> {
                    // "mov x8, #0x1234"
                    if (count == 2 && isXNumber(instruction.operand(0), target) && isInteger(instruction.operand(1))) {
                        return OptionalLong.of(((value(instruction.operand(1)) & ~keptMask) | kept) + add);
                    }
                }
                case "add" -> {
                    // "add x8, x8, #0x123"
                    if (count == 3 && isXNumber(instruction.operand(0), target) && isXNumber(instruction.operand(1), target)
                            && isUnsignedInteger(instruction.operand(2)) && keptMask == 0) {
                        add += value(instruction.operand(2));
                        continue;
                    }
                }
                case "adrp" -> {
                    // "adrp x8, 0x12345000"
                    if (count == 2 && isXNumber(instruction.operand(0), target) && instruction.operand(1) instanceof Label page
                            && keptMask == 0) {
                        return OptionalLong.of(page.address() + add);
                    }
                }
                default -> {
                }
            }
            if (writes(instruction, target)) {
                return OptionalLong.empty();
            }
        }
        return OptionalLong.empty();
    }

    private static boolean isXNumber(Operand operand, int number) {
        return isX(operand) && ((Register) operand).number() == number;
    }

    private static boolean isDecimalLsl(Operand operand) {
        return operand instanceof Shift shift && shift.operation().equals("lsl") && shift.amount() != null
                && shift.amount().format() == Immediate.DECIMAL && shift.amount().value() >= 0;
    }

    // Whether an instruction's first operand, its destination for the instructions that
    // matter here, is x<register> or w<register>.
    private static boolean writes(Instruction instruction, int register) {
        return instruction.operandCount() > 0 && isGeneral(instruction.operand(0))
                && ((Register) instruction.operand(0)).number() == register;
    }
}
