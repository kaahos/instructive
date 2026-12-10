package instructive.disassemble;

import instructive.disassemble.aarch64.Aarch64RegisterModel;
import instructive.disassemble.x86.X86RegisterModel;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/** Which registers instructions of one architecture read and write. */
public interface RegisterModel {

    /** The registers {@code instruction} reads and writes; {@link RegisterUsage#UNKNOWN} if it wasn't decoded. */
    RegisterUsage usage(Instruction instruction);

    /**
     * The registers {@code instruction} reads to form memory addresses: those inside its
     * memory operands' brackets, by canonical name, as {@link #usage} names them. A load's
     * memory access waits only for these, not for the other registers it reads (the
     * register operand of an x86 {@code add eax, dword ptr [rbx]}).
     */
    default Set<String> addresses(Instruction instruction) {
        return Set.of();
    }

    /** The register model for an {@code os.arch} value, if there is one. */
    static Optional<RegisterModel> forArchitecture(String arch) {
        return switch (arch.toLowerCase(Locale.ROOT)) {
            case "aarch64", "arm64" -> Optional.of(new Aarch64RegisterModel());
            case "amd64", "x86_64" -> Optional.of(new X86RegisterModel());
            default -> Optional.empty();
        };
    }
}
