package instructive.analyse;

import instructive.analyse.aarch64.Aarch64InlineCacheModel;
import instructive.analyse.x86.X86InlineCacheModel;
import instructive.disassemble.Instruction;
import java.util.Locale;
import java.util.Optional;

/**
 * How one architecture's compiled code sets up an inline cache call, as
 * {@link MegamorphicCallRule} needs to know it. C2 makes a virtual call it can't bind or
 * inline through an inline cache: just before the call, it moves the cache's data, an
 * immediate, into a register of HotSpot's choosing ({@code x9} on AArch64, {@code rax}
 * on x86-64), and the callee or dispatch stub reads it from there.
 */
public interface InlineCacheModel {

    /**
     * Whether {@code instruction} moves (part of) an immediate into the inline cache
     * register and does nothing else: {@code mov}/{@code movk x9, #...}, or
     * {@code movabs rax, ...}.
     */
    boolean loadsInlineCache(Instruction instruction);

    /** The model for an {@code os.arch} value, if there is one. */
    static Optional<InlineCacheModel> forArchitecture(String arch) {
        return switch (arch.toLowerCase(Locale.ROOT)) {
            case "aarch64", "arm64" -> Optional.of(new Aarch64InlineCacheModel());
            case "amd64", "x86_64" -> Optional.of(new X86InlineCacheModel());
            default -> Optional.empty();
        };
    }
}
