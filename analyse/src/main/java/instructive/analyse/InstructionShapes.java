package instructive.analyse;

import instructive.analyse.aarch64.Aarch64InstructionShapes;
import instructive.analyse.x86.X86InstructionShapes;
import java.util.Locale;
import java.util.Optional;

/**
 * Reduces an instruction's text, as the disassemblers print it, to the shape that decides
 * its cost on a microarchitecture: the mnemonic and the kinds of its operands, without
 * which registers or values they are. {@link InstructionCosts} tables are keyed by shape,
 * so one measured text covers every instruction of its shape.
 *
 * <p>Two shapes are given. The {@linkplain #generic generic} shape abstracts every
 * register to its class and every immediate to {@code I}. The {@linkplain #specific
 * specific} shape keeps immediate values, memory operands' structure and which registers
 * repeat ({@code eor x0, x1, x1}, {@code xor eax, eax}), which some cores cost
 * differently: zeroing idioms, cheap shifts in {@code add x0, x1, x2, lsl #2},
 * three-component {@code lea}. Tables keep a specific shape only where it costs
 * differently from its generic shape. Branch targets are abstracted in both.
 */
public interface InstructionShapes {

    /** The shape with registers as classes and immediates as {@code I}. */
    String generic(String text);

    /** The shape keeping immediates, addressing structure and repeated registers. */
    String specific(String text);

    /** The shapes of an {@code os.arch}, or empty if it isn't supported. */
    static Optional<InstructionShapes> forArchitecture(String arch) {
        return switch (arch.toLowerCase(Locale.ROOT)) {
            case "aarch64", "arm64" -> Optional.of(new Aarch64InstructionShapes());
            case "amd64", "x86_64" -> Optional.of(new X86InstructionShapes());
            default -> Optional.empty();
        };
    }
}
