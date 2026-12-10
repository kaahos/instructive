package instructive.analyse;

import instructive.analyse.aarch64.Aarch64InductionModel;
import instructive.analyse.x86.X86InductionModel;
import instructive.disassemble.Instruction;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * The instructions of one architecture that step a loop's induction variables and use
 * them to reach the elements of arrays, as {@link NotUnrolledLoopRule} needs to know
 * them. Registers are named canonically, as the architecture's
 * {@link instructive.disassemble.RegisterModel} names them.
 */
public interface InductionModel {

    /**
     * A constant added to a register.
     *
     * @param amount the constant, negative for a subtraction
     * @param wide   whether the register written is 64 bits
     */
    record Step(long amount, boolean wide) {}

    /**
     * A memory access through a base register.
     *
     * @param base        the base register
     * @param elementSize the size of one element accessed (one register of a pair)
     */
    record Access(String base, int elementSize) {}

    /**
     * The constant {@code instruction} adds to a register, and nothing else:
     * {@code add w1, w1, #0x1}, {@code sub x2, x3, #0x10}, {@code inc ecx},
     * {@code add r8d, 0x4}.
     */
    Optional<Step> step(Instruction instruction);

    /** Whether {@code instruction} copies one register to another unchanged. */
    boolean isMove(Instruction instruction);

    /**
     * The registers {@code instruction} uses as an index counting elements: extended or
     * scaled in an operand ({@code w13, sxtw #2}, {@code [rsi + 4*rcx + 0x10]}), or
     * scaled or extended by the instruction itself ({@code sbfiz x10, x29, #2, #32},
     * {@code movsxd r10, ecx}).
     */
    Set<String> indexes(Instruction instruction);

    /** The base register and element size of a load or store, if it has both. */
    Optional<Access> access(Instruction instruction);

    /** The model for an {@code os.arch} value, if there is one. */
    static Optional<InductionModel> forArchitecture(String arch) {
        return switch (arch.toLowerCase(Locale.ROOT)) {
            case "aarch64", "arm64" -> Optional.of(new Aarch64InductionModel());
            case "amd64", "x86_64" -> Optional.of(new X86InductionModel());
            default -> Optional.empty();
        };
    }
}
