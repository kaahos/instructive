package instructive.analyse.x86;

import instructive.disassemble.Operand.Pointer;
import instructive.disassemble.Operand.Register;
import instructive.disassemble.Operand;
import instructive.disassemble.x86.X86Registers;
import java.util.Optional;

/**
 * A memory operand of {@link instructive.disassemble.x86.X86Disassembler}'s,
 * {@code dword ptr [rsi + 4*rcx + 0x10]}: its registers by canonical name.
 *
 * @param base  the base register, or null if there is none ({@code [8*r11 + 0xc]})
 * @param index the index register, or null if there is none
 * @param scale the index's scale, 1 if it has none
 * @param displacement the constant added
 * @param size  the size of the access in bytes, from its {@code ptr} keyword, or 0 if it
 *              has none ({@code lea}'s, {@code nop}'s) or is another size ({@code tbyte})
 */
record X86Address(String base, String index, int scale, long displacement, int size) {

    /**
     * The memory operand {@code operand} is, if it is one this can read: not masked or
     * broadcast, its registers all tracked ({@code rip} and {@code riz} aren't), and not a
     * negative absolute address.
     */
    static Optional<X86Address> of(Operand operand) {
        if (!(operand instanceof Pointer pointer) || !pointer.broadcast().isEmpty()) {
            return Optional.empty();
        }
        String base = null;
        if (pointer.base() != null) {
            base = pointer.base().canonical();
            if (base == null) {
                return Optional.empty();
            }
        }
        String index = null;
        int scale = 1;
        Register written = pointer.index();
        if (written != null) {
            index = written.canonical();
            if (index == null) {
                return Optional.empty();
            }
            scale = pointer.scale();
        }
        if (base == null && index == null && pointer.displacement() < 0) {
            return Optional.empty();
        }
        return Optional.of(new X86Address(base, index, scale, pointer.displacement(), size(pointer.size())));
    }

    /** Whether {@code operand} is a general purpose register, of any width. */
    static boolean isGeneralRegister(Operand operand) {
        return X86Registers.isGeneral(operand);
    }

    private static int size(int size) {
        return switch (size) {
            case 1, 2, 4, 8, 16, 32, 64 -> size;
            default -> 0;
        };
    }
}
