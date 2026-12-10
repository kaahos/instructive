package instructive.analyse;

import instructive.analyse.aarch64.Aarch64CheckModel;
import instructive.analyse.x86.X86CheckModel;
import instructive.disassemble.Instruction;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;

/**
 * The instructions of one architecture that make up C2's explicit null and range checks
 * and the failure paths they branch to, as {@link FailedCheckRule} needs to know them.
 * Registers are named canonically, as the architecture's
 * {@link instructive.disassemble.RegisterModel} names them.
 */
public interface CheckModel {

    /**
     * Where the conditional branch at {@code branch} tests a register for zero, if it
     * does: the index of the instruction reading the register, which is the branch itself
     * ({@code cbz w13}) or the test before it ({@code test edx, edx} then {@code je}, or
     * {@code jbe}: unsigned, at most zero).
     */
    OptionalInt zeroTest(List<Instruction> code, int branch);

    /**
     * The two registers compared by an unsigned compare and branch, if the conditional
     * branch at {@code branch} is one: {@code cmp w1, w2} then {@code b.hs},
     * {@code cmp ebx, r8d} then {@code jae}, the compare being the instruction before
     * the branch. An index against a length, or a length against an index.
     */
    Optional<List<String>> unsignedCompare(List<Instruction> code, int branch);

    /**
     * The request {@code instruction} passes to an uncommon trap, if it moves a negative
     * immediate into the trap's argument register ({@code mov w1, #-0x1c},
     * {@code mov esi, 0xffffffe4}).
     */
    OptionalInt trapRequest(Instruction instruction);

    /**
     * Whether {@code instruction} pops the method's frame, as code leaving the method
     * does: {@code ldp x29, x30, [sp, ...]}, {@code pop rbp}.
     */
    boolean popsFrame(Instruction instruction);

    /**
     * The registers {@code instruction} dereferences as an object's address: a load's or
     * store's base register, and on x86 a compressed oop decoded in the operand
     * ({@code [r12 + 8*r11 + 0xc]}).
     */
    Set<String> dereferences(Instruction instruction);

    /**
     * Whether {@code instruction} computes an address from the registers it reads, as
     * decoding a compressed oop does: a register move, shift or add.
     */
    boolean derivesAddress(Instruction instruction);

    /** The model for an {@code os.arch} value, if there is one. */
    static Optional<CheckModel> forArchitecture(String arch) {
        return switch (arch.toLowerCase(Locale.ROOT)) {
            case "aarch64", "arm64" -> Optional.of(new Aarch64CheckModel());
            case "amd64", "x86_64" -> Optional.of(new X86CheckModel());
            default -> Optional.empty();
        };
    }
}
