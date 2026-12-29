package instructive.analyse.x86;

import instructive.analyse.SpillModel;
import instructive.disassemble.Instruction;
import instructive.disassemble.Operand.Register;
import instructive.disassemble.Operand;
import instructive.disassemble.x86.X86Registers;
import java.util.Optional;

/**
 * {@link SpillModel} for x86-64: {@code movd}/{@code movq} (and their VEX forms) between an
 * {@code xmm} register and a general purpose one, as C2 emits them to spill.
 */
public final class X86SpillModel implements SpillModel {

    @Override
    public Optional<Direction> transfer(Instruction instruction) {
        switch (instruction.mnemonic()) {
            case "movd", "movq", "vmovd", "vmovq" -> {
            }
            default -> {
                return Optional.empty();
            }
        }
        if (!instruction.hasOperandList() || instruction.operandCount() != 2) {
            return Optional.empty();
        }
        Operand first = instruction.operand(0);
        Operand second = instruction.operand(1);
        if (isXmm(first) && isGeneral(second)) {
            return Optional.of(Direction.TO_VECTOR);
        }
        if (isGeneral(first) && isXmm(second)) {
            return Optional.of(Direction.FROM_VECTOR);
        }
        return Optional.empty();
    }

    private static boolean isXmm(Operand operand) {
        return operand instanceof Register register && register.bank() == X86Registers.XMM;
    }

    // A 64- or 32-bit general register: rax, r8, r8d, eax; not ax or al.
    private static boolean isGeneral(Operand operand) {
        if (!(operand instanceof Register register) || !X86Registers.isGeneral(register)) {
            return false;
        }
        String name = register.name();
        return name.charAt(0) == 'r' || name.charAt(0) == 'e' && name.length() == 3;
    }
}
