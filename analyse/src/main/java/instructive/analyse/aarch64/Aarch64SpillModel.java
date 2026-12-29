package instructive.analyse.aarch64;

import static instructive.disassemble.aarch64.Aarch64Operands.isGeneral;

import instructive.analyse.SpillModel;
import instructive.disassemble.Instruction;
import instructive.disassemble.Operand;
import instructive.disassemble.Operand.Register;
import java.util.Optional;

/**
 * {@link SpillModel} for AArch64: {@code fmov} between a {@code d}/{@code s}/{@code h}
 * register (or the upper half, {@code v.d[1]}) and an {@code x}/{@code w} register, and lane
 * moves ({@code mov v.d[0], x}, an {@code ins}; {@code mov x, v.d[0]}, a {@code umov}).
 */
public final class Aarch64SpillModel implements SpillModel {

    @Override
    public Optional<Direction> transfer(Instruction instruction) {
        switch (instruction.mnemonic()) {
            case "fmov", "mov", "ins", "umov" -> {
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
        if (isVector(first) && isGeneral(second)) {
            return Optional.of(Direction.TO_VECTOR);
        }
        if (isGeneral(first) && isVector(second)) {
            return Optional.of(Direction.FROM_VECTOR);
        }
        return Optional.empty();
    }

    // A d, s or h register, or one lane of b, h, s or d elements of a v register: "d0",
    // "v1.d[1]".
    private static boolean isVector(Operand operand) {
        if (!(operand instanceof Register register)) {
            return false;
        }
        char bank = register.bank();
        if (bank == 'd' || bank == 's' || bank == 'h') {
            return register.suffix().isEmpty();
        }
        String suffix = register.suffix();
        return bank == 'v' && register.lane() >= 0 && suffix.length() > 2 && "bhsd".indexOf(suffix.charAt(1)) >= 0
                && suffix.charAt(2) == '[';
    }
}
