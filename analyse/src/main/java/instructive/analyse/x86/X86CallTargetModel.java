package instructive.analyse.x86;

import instructive.analyse.CallTargetModel;
import instructive.disassemble.Instruction;
import instructive.disassemble.InstructionKind;
import instructive.disassemble.Operand.Pointer;
import instructive.disassemble.Operand;
import instructive.disassemble.x86.X86Registers;
import java.util.List;
import java.util.OptionalLong;

/**
 * {@link CallTargetModel} for x86-64, over {@link instructive.disassemble.x86.X86Disassembler}'s
 * text: a direct {@code call} says where it goes; {@code call r10} goes where the
 * instruction before it put in {@code r10}: {@code movabs r10, imm64}, {@code mov r10, imm}
 * or {@code lea r10, [rip + d]} (from the end of the {@code lea}).
 */
public final class X86CallTargetModel implements CallTargetModel {

    @Override
    public OptionalLong target(List<Instruction> code, int start, int index) {
        Instruction call = code.get(index);
        if (call.kind() == InstructionKind.CALL) {
            return call.branchTarget();
        }
        if (call.kind() != InstructionKind.INDIRECT_CALL || !call.hasOperandList() || call.operandCount() != 1
                || !X86Registers.isWide(call.operand(0))) {
            return OptionalLong.empty();
        }
        Operand target = call.operand(0);
        for (int i = index - 1; i >= Math.max(start, index - SEARCH); i--) {
            Instruction instruction = code.get(i);
            if (instruction.kind().isControlFlow()) {
                break;
            }
            if (!instruction.hasOperandList() || instruction.operandCount() < 2) {
                continue;
            }
            Operand first = instruction.operand(0);
            if (instruction.mnemonic().equals("movabs") || instruction.mnemonic().equals("mov")) {
                // "movabs r10, 0x7f0012345678"
                if (instruction.operandCount() == 2 && first == target
                        && X86Operands.isUnsignedImmediate(instruction.operand(1))) {
                    return OptionalLong.of(X86Operands.value(instruction.operand(1)));
                }
            } else if (instruction.mnemonic().equals("lea")) {
                // "lea r10, [rip + 0x1234]"
                Pointer address = X86Operands.plainPointer(instruction.operand(1));
                if (instruction.operandCount() == 2 && first == target && address != null && address.size() == 0
                        && address.base() == X86Registers.RIP && address.index() == null) {
                    long next = instruction.address() + instruction.length();
                    return OptionalLong.of(next + address.displacement());
                }
            }
            // Anything else writing the register (a 64-bit name is enough: C2 loads call
            // addresses whole) means the address isn't a constant here.
            if (first == target) {
                return OptionalLong.empty();
            }
        }
        return OptionalLong.empty();
    }
}
