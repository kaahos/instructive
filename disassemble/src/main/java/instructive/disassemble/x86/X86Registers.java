package instructive.disassemble.x86;

import instructive.disassemble.Operand;
import instructive.disassemble.Operand.Register;

/**
 * The x86-64 registers {@link X86Disassembler} names, interned, so they compare by identity.
 * Banks are upper case, apart from AArch64's: {@link #GENERAL_64} {@code 'Q'}, {@link #GENERAL_32}
 * {@code 'D'}, {@link #GENERAL_16} {@code 'W'}, {@link #GENERAL_8} {@code 'B'} (the low bytes,
 * {@code spl}, {@code r8b}...), {@link #HIGH_8} {@code 'H'} ({@code ah}..{@code bh}, numbers
 * 4 to 7 as encoded), {@link #XMM} {@code 'X'}, {@link #YMM} {@code 'Y'}, {@link #ZMM} {@code 'Z'},
 * {@link #MASK} {@code 'K'}, {@link #MMX} {@code 'M'}, {@link #TILE} {@code 'T'} and
 * {@link #PSEUDO} {@code 'I'} ({@code rip}, {@code eip}, {@code riz}, {@code eiz}). A
 * register's canonical name is {@link X86RegisterModel}'s: {@code rax}..{@code r15} for
 * general registers of every width, {@code xmm0}..{@code xmm31} for vectors of every width,
 * {@code k0}..{@code k7}, and null for the rest.
 */
public final class X86Registers {
    public static final char GENERAL_64 = 'Q';
    public static final char GENERAL_32 = 'D';
    public static final char GENERAL_16 = 'W';
    public static final char GENERAL_8 = 'B';
    public static final char HIGH_8 = 'H';
    public static final char XMM = 'X';
    public static final char YMM = 'Y';
    public static final char ZMM = 'Z';
    public static final char MASK = 'K';
    public static final char MMX = 'M';
    public static final char TILE = 'T';
    public static final char PSEUDO = 'I';

    private static final Register[] Q = general(X86Disassembler.GPR64, GENERAL_64);
    private static final Register[] D = general(X86Disassembler.GPR32, GENERAL_32);
    private static final Register[] W = general(X86Disassembler.GPR16, GENERAL_16);
    private static final Register[] B = general(X86Disassembler.GPR8, GENERAL_8);
    private static final Register[] H = new Register[8];
    private static final Register[] X = vectors("xmm", XMM);
    private static final Register[] Y = vectors("ymm", YMM);
    private static final Register[] Z = vectors("zmm", ZMM);
    private static final Register[] K = new Register[8];
    private static final Register[] MM = new Register[8];
    private static final Register[] TMM = new Register[8];

    public static final Register RIP = new Register("rip", "", null, PSEUDO, 0, -1);
    public static final Register EIP = new Register("eip", "", null, PSEUDO, 1, -1);
    public static final Register RIZ = new Register("riz", "", null, PSEUDO, 2, -1);
    public static final Register EIZ = new Register("eiz", "", null, PSEUDO, 3, -1);

    static {
        for (int i = 4; i < 8; i++) {
            H[i] = new Register(X86Disassembler.GPR8_LEGACY[i], "", X86Disassembler.GPR64[i - 4], HIGH_8, i, -1);
        }
        for (int i = 0; i < 8; i++) {
            K[i] = new Register("k" + i, "", "k" + i, MASK, i, -1);
            MM[i] = new Register("mm" + i, "", null, MMX, i, -1);
            TMM[i] = new Register("tmm" + i, "", null, TILE, i, -1);
        }
    }

    private X86Registers() {
    }

    private static Register[] general(String[] names, char bank) {
        Register[] registers = new Register[names.length];
        for (int i = 0; i < names.length; i++) {
            registers[i] = new Register(names[i], "", X86Disassembler.GPR64[i], bank, i, -1);
        }
        return registers;
    }

    private static Register[] vectors(String prefix, char bank) {
        Register[] registers = new Register[32];
        for (int i = 0; i < 32; i++) {
            registers[i] = new Register(prefix + i, "", "xmm" + i, bank, i, -1);
        }
        return registers;
    }

    /** General register {@code number} at {@code bits}: 8 without REX naming {@code ah}..{@code bh} for 4 to 7. */
    public static Register general(int number, int bits, boolean rex) {
        return switch (bits) {
            case 8 -> rex || number < 4 || number >= 8 ? B[number] : H[number];
            case 16 -> W[number];
            case 32 -> D[number];
            default -> Q[number];
        };
    }

    public static Register q(int number) {
        return Q[number];
    }

    public static Register d(int number) {
        return D[number];
    }

    public static Register xmm(int number) {
        return X[number];
    }

    public static Register ymm(int number) {
        return Y[number];
    }

    public static Register zmm(int number) {
        return Z[number];
    }

    public static Register k(int number) {
        return K[number];
    }

    public static Register mm(int number) {
        return MM[number];
    }

    public static Register tmm(int number) {
        return TMM[number];
    }

    /** Whether the operand is a general register of any width. */
    public static boolean isGeneral(Operand operand) {
        return operand instanceof Register register && isGeneral(register);
    }

    /** Whether the register is a general register of any width. */
    public static boolean isGeneral(Register register) {
        char bank = register.bank();
        return bank == GENERAL_64 || bank == GENERAL_32 || bank == GENERAL_16 || bank == GENERAL_8 || bank == HIGH_8;
    }

    /** Whether the operand is a 64-bit general register. */
    public static boolean isWide(Operand operand) {
        return operand instanceof Register register && register.bank() == GENERAL_64;
    }

    /** Whether the operand is an xmm, ymm or zmm register. */
    public static boolean isVector(Operand operand) {
        return operand instanceof Register register
                && (register.bank() == XMM || register.bank() == YMM || register.bank() == ZMM);
    }

    /** The operand's canonical register, if it is a register with one; else null. */
    public static String canonical(Operand operand) {
        return operand instanceof Register register ? register.canonical() : null;
    }
}
