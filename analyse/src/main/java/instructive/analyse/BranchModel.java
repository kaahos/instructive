package instructive.analyse;

import instructive.analyse.aarch64.Aarch64BranchModel;
import instructive.analyse.x86.X86BranchModel;
import instructive.disassemble.Instruction;
import java.util.Locale;
import java.util.Optional;

/**
 * Where one architecture's conditional branches get their conditions, and which of its
 * instructions read memory, as {@link UnpredictableBranchRule} needs to know them.
 */
public interface BranchModel {

    /**
     * Whether a conditional branch tests a register itself ({@code cbz}, {@code tbnz})
     * rather than condition flags set before it ({@code b.ne}, {@code jne}).
     */
    boolean testsRegister(Instruction branch);

    /** Whether {@code instruction} sets the condition flags a conditional branch tests. */
    boolean setsFlags(Instruction instruction);

    /**
     * Whether {@code instruction} reads memory: a load, or on x86 any instruction with a
     * memory source operand ({@code cmp ecx, dword ptr [rsi + 0xc]}).
     */
    boolean loads(Instruction instruction);

    /** The model for an {@code os.arch} value, if there is one. */
    static Optional<BranchModel> forArchitecture(String arch) {
        return switch (arch.toLowerCase(Locale.ROOT)) {
            case "aarch64", "arm64" -> Optional.of(new Aarch64BranchModel());
            case "amd64", "x86_64" -> Optional.of(new X86BranchModel());
            default -> Optional.empty();
        };
    }
}
