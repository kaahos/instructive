package instructive.disassemble.aarch64;

import static instructive.disassemble.InstructionKind.LOAD;
import static instructive.disassemble.InstructionKind.SIMD;
import static instructive.disassemble.InstructionKind.STORE;

import instructive.disassemble.Instruction;
import instructive.disassemble.InstructionKind;
import instructive.disassemble.Operand;
import instructive.disassemble.Operand.Immediate;
import instructive.disassemble.Operand.Memory;
import instructive.disassemble.Operand.Register;
import instructive.disassemble.Operand.RegisterList;
import instructive.disassemble.Operand.Shift;
import instructive.disassemble.Operand.Word;
import java.util.Locale;
import java.util.OptionalLong;

/**
 * Decodes Advanced SIMD for {@link Aarch64Disassembler}: vector and scalar data processing
 * (including half precision, dot products, complex arithmetic, matrix multiplies and
 * bfloat16), the AES, SHA and SHA-3 cryptographic extensions, and loads and stores of
 * structures. Data processing is {@link InstructionKind#SIMD}, structure loads and stores
 * {@link InstructionKind#LOAD} and {@link InstructionKind#STORE}. Text follows LLVM, as the
 * rest of the decoder does; encodings LLVM rejects, and the SM3/SM4 and FP8 extensions,
 * come back as {@code .word}.
 */
final class AdvancedSimd {

    private static final String[] ARRANGEMENTS = {"8b", "16b", "4h", "8h", "2s", "4s", "1d", "2d"};
    private static final String SCALARS = "bhsdq";

    private final int w;
    private final long address;
    private final boolean q;
    private final boolean u;
    private final int size;
    private final int rd;
    private final int rn;
    private final int rm;

    private AdvancedSimd(int word, long address) {
        this.w = word;
        this.address = address;
        this.q = bit(30);
        this.u = bit(29);
        this.size = field(22, 2);
        this.rd = field(0, 5);
        this.rn = field(5, 5);
        this.rm = field(16, 5);
    }

    /** Decodes a word in the data processing space of floating point and SIMD (op0 x111). */
    static Instruction dataProcessing(int word, long address) {
        return new AdvancedSimd(word, address).dataProcessing();
    }

    /** Decodes a word in the loads and stores space with bit 26 set and bits 29-28 clear. */
    static Instruction structures(int word, long address) {
        return new AdvancedSimd(word, address).structures();
    }

    private Instruction dataProcessing() {
        if ((w & 0xFF00_0000) == 0xCE00_0000) {
            return cryptographicExtensions();
        }
        if (bit(31)) {
            return unknown();
        }
        if ((w & 0xFFFE_0C00) == 0x4E28_0800) {
            return aes();
        }
        if ((w & 0xFFE0_8C00) == 0x5E00_0000) {
            return shaThreeRegister();
        }
        if ((w & 0xFFFE_0C00) == 0x5E28_0800) {
            return shaTwoRegister();
        }
        boolean scalar = bit(30) && bit(28);
        if (bit(28) && !scalar) {
            return unknown();
        }
        if (!bit(24)) {
            if ((w & 0x0F20_0400) == 0x0E20_0400) {
                return threeSame(scalar);
            }
            if ((w & 0x0F60_C400) == 0x0E40_0400) {
                return threeSameHalf(scalar);
            }
            if ((w & 0x0F20_8400) == 0x0E00_8400) {
                return threeSameExtra(scalar);
            }
            if ((w & 0x0F20_0C00) == 0x0E20_0000) {
                return threeDifferent(scalar);
            }
            if ((w & 0x0F3E_0C00) == 0x0E20_0800) {
                return twoRegisterMisc(scalar, false);
            }
            if ((w & 0x0F7E_0C00) == 0x0E78_0800) {
                return twoRegisterMisc(scalar, true);
            }
            if ((w & 0x0F3E_0C00) == 0x0E30_0800) {
                return scalar ? pairwise() : acrossLanes();
            }
            if ((w & 0x0FE0_8400) == 0x0E00_0400) {
                return copy(scalar);
            }
            if (!scalar && (w & 0x3F20_8C00) == 0x0E00_0800) {
                return permute();
            }
            if (!scalar && (w & 0x3F20_8400) == 0x2E00_0000) {
                return extract();
            }
            if (!scalar && (w & 0x3F20_8C00) == 0x0E00_0000) {
                return tableLookup();
            }
            return unknown();
        }
        if (!bit(10)) {
            return indexedElement(scalar);
        }
        if (field(19, 4) == 0) {
            return scalar || bit(23) ? unknown() : modifiedImmediate();
        }
        return bit(23) ? unknown() : shiftByImmediate(scalar);
    }

    // Three registers of the same type

    private static final String[] THREE_SAME_SIGNED = {
        "shadd", "sqadd", "srhadd", null, "shsub", "sqsub", "cmgt", "cmge",
        "sshl", "sqshl", "srshl", "sqrshl", "smax", "smin", "sabd", "saba",
        "add", "cmtst", "mla", "mul", "smaxp", "sminp", "sqdmulh", "addp"
    };
    private static final String[] THREE_SAME_UNSIGNED = {
        "uhadd", "uqadd", "urhadd", null, "uhsub", "uqsub", "cmhi", "cmhs",
        "ushl", "uqshl", "urshl", "uqrshl", "umax", "umin", "uabd", "uaba",
        "sub", "cmeq", "mls", "pmul", "umaxp", "uminp", "sqrdmulh", null
    };
    // Floating point, by U, then bit 23, then the low three bits of the opcode.
    private static final String[][] THREE_SAME_FLOAT = {
        {"fmaxnm", "fmla", "fadd", "fmulx", "fcmeq", null, "fmax", "frecps"},
        {"fminnm", "fmls", "fsub", null, null, null, "fmin", "frsqrts"},
        {"fmaxnmp", null, "faddp", "fmul", "fcmge", "facge", "fmaxp", "fdiv"},
        {"fminnmp", null, "fabd", null, "fcmgt", "facgt", "fminp", null},
    };

    private Instruction threeSame(boolean scalar) {
        int opcode = field(11, 5);
        if (opcode >= 0b11000) {
            boolean high = bit(23);
            boolean dbl = bit(22);
            String mnemonic = THREE_SAME_FLOAT[(u ? 2 : 0) + (high ? 1 : 0)][opcode & 7];
            if (opcode == 0b11101 && !u) {
                // FMLAL/FMLSL (FHM): half precision products accumulated into singles.
                if (scalar || dbl) {
                    return unknown();
                }
                return simd(high ? "fmlsl" : "fmlal", vector(rd, q ? "4s" : "2s"), vector(rn, q ? "4h" : "2h"), vector(rm, q ? "4h" : "2h"));
            }
            if (opcode == 0b11001 && u) {
                if (scalar || dbl) {
                    return unknown();
                }
                return simd(high ? "fmlsl2" : "fmlal2", vector(rd, q ? "4s" : "2s"), vector(rn, q ? "4h" : "2h"), vector(rm, q ? "4h" : "2h"));
            }
            if (mnemonic == null) {
                return unknown();
            }
            if (scalar) {
                if (!SCALAR_FLOAT_THREE_SAME.contains(" " + mnemonic + " ")) {
                    return unknown();
                }
                char type = dbl ? 'd' : 's';
                return simd(mnemonic, Aarch64Operands.scalar(type, rd), Aarch64Operands.scalar(type, rn), Aarch64Operands.scalar(type, rm));
            }
            if (dbl && !q) {
                return unknown();
            }
            String t = dbl ? "2d" : q ? "4s" : "2s";
            return simd(mnemonic, vector(rd, t), vector(rn, t), vector(rm, t));
        }
        if (opcode == 0b00011) {
            if (scalar) {
                return unknown();
            }
            String t = q ? "16b" : "8b";
            String mnemonic = (u ? new String[] {"eor", "bsl", "bit", "bif"} : new String[] {"and", "bic", "orr", "orn"})[size];
            if (mnemonic.equals("orr") && rn == rm) {
                return simd("mov", vector(rd, t), vector(rn, t));
            }
            return simd(mnemonic, vector(rd, t), vector(rn, t), vector(rm, t));
        }
        String mnemonic = (u ? THREE_SAME_UNSIGNED : THREE_SAME_SIGNED)[opcode];
        if (mnemonic == null) {
            return unknown();
        }
        if (scalar) {
            switch (opcode) {
                case 0b00001, 0b00101, 0b01001, 0b01011 -> {
                    // Saturating arithmetic and shifts: any element size.
                }
                case 0b00110, 0b00111, 0b01000, 0b01010, 0b10000, 0b10001 -> {
                    if (size != 3) {
                        return unknown();
                    }
                }
                case 0b10110 -> {
                    if (size != 1 && size != 2) {
                        return unknown();
                    }
                }
                default -> {
                    return unknown();
                }
            }
            char type = SCALARS.charAt(size);
            return simd(mnemonic, Aarch64Operands.scalar(type, rd), Aarch64Operands.scalar(type, rn), Aarch64Operands.scalar(type, rm));
        }
        switch (opcode) {
            case 0b10011 -> {
                // MUL; PMUL bytes only.
                if (size == 3 || (u && size != 0)) {
                    return unknown();
                }
            }
            case 0b10110 -> {
                if (size == 0 || size == 3) {
                    return unknown();
                }
            }
            case 0b00000, 0b00010, 0b00100, 0b01100, 0b01101, 0b01110, 0b01111, 0b10010, 0b10100, 0b10101 -> {
                if (size == 3) {
                    return unknown();
                }
            }
            default -> {
                if (size == 3 && !q) {
                    return unknown();
                }
            }
        }
        String t = arrangement(size, q);
        return simd(mnemonic, vector(rd, t), vector(rn, t), vector(rm, t));
    }

    private static final String SCALAR_FLOAT_THREE_SAME = " fmulx fcmeq frecps frsqrts fcmge facge fabd fcmgt facgt ";

    private Instruction threeSameHalf(boolean scalar) {
        int opcode = field(11, 3);
        boolean high = bit(23);
        String mnemonic = THREE_SAME_FLOAT[(u ? 2 : 0) + (high ? 1 : 0)][opcode];
        if (mnemonic == null) {
            return unknown();
        }
        if (scalar) {
            if (!SCALAR_FLOAT_THREE_SAME.contains(" " + mnemonic + " ")) {
                return unknown();
            }
            return simd(mnemonic, Aarch64Operands.scalar('h', rd), Aarch64Operands.scalar('h', rn), Aarch64Operands.scalar('h', rm));
        }
        String t = q ? "8h" : "4h";
        return simd(mnemonic, vector(rd, t), vector(rn, t), vector(rm, t));
    }

    private Instruction threeSameExtra(boolean scalar) {
        int opcode = field(11, 4);
        if (scalar) {
            if (!u || opcode > 1 || size == 0 || size == 3) {
                return unknown();
            }
            char type = SCALARS.charAt(size);
            return simd(opcode == 0 ? "sqrdmlah" : "sqrdmlsh", Aarch64Operands.scalar(type, rd), Aarch64Operands.scalar(type, rn), Aarch64Operands.scalar(type, rm));
        }
        String wide = q ? "4s" : "2s";
        String bytes = q ? "16b" : "8b";
        if (opcode <= 1) {
            if (!u || size == 0 || size == 3) {
                return unknown();
            }
            String t = arrangement(size, q);
            return simd(opcode == 0 ? "sqrdmlah" : "sqrdmlsh", vector(rd, t), vector(rn, t), vector(rm, t));
        }
        if (opcode == 0b0010 || opcode == 0b0011) {
            if (size != 2 || (opcode == 0b0011 && u)) {
                return unknown();
            }
            String mnemonic = opcode == 0b0011 ? "usdot" : u ? "udot" : "sdot";
            return simd(mnemonic, vector(rd, wide), vector(rn, bytes), vector(rm, bytes));
        }
        if (opcode == 0b0100 || opcode == 0b0101) {
            if (size != 2 || !q || (opcode == 0b0101 && u)) {
                return unknown();
            }
            String mnemonic = opcode == 0b0101 ? "usmmla" : u ? "ummla" : "smmla";
            return simd(mnemonic, vector(rd, "4s"), vector(rn, "16b"), vector(rm, "16b"));
        }
        if (!u) {
            return unknown();
        }
        if ((opcode & 0b1100) == 0b1000) {
            if (size == 0 || (size == 3 && !q)) {
                return unknown();
            }
            String t = arrangement(size, q);
            return simd("fcmla", vector(rd, t), vector(rn, t), vector(rm, t), Immediate.decimal((opcode & 3) * 90));
        }
        if (opcode == 0b1100 || opcode == 0b1110) {
            if (size == 0 || (size == 3 && !q)) {
                return unknown();
            }
            String t = arrangement(size, q);
            return simd("fcadd", vector(rd, t), vector(rn, t), vector(rm, t), Immediate.decimal((opcode == 0b1100 ? 90 : 270)));
        }
        if (opcode == 0b1111 && size == 1) {
            return simd("bfdot", vector(rd, wide), vector(rn, q ? "8h" : "4h"), vector(rm, q ? "8h" : "4h"));
        }
        if (opcode == 0b1101 && size == 1 && q) {
            return simd("bfmmla", vector(rd, "4s"), vector(rn, "8h"), vector(rm, "8h"));
        }
        if (opcode == 0b1111 && size == 3) {
            return simd(q ? "bfmlalt" : "bfmlalb", vector(rd, "4s"), vector(rn, "8h"), vector(rm, "8h"));
        }
        return unknown();
    }

    // Three registers of different types: long, wide and narrowing high half

    private static final String[] THREE_DIFFERENT_SIGNED = {
        "saddl", "saddw", "ssubl", "ssubw", "addhn", "sabal", "subhn", "sabdl",
        "smlal", "sqdmlal", "smlsl", "sqdmlsl", "smull", "sqdmull", "pmull", null
    };
    private static final String[] THREE_DIFFERENT_UNSIGNED = {
        "uaddl", "uaddw", "usubl", "usubw", "raddhn", "uabal", "rsubhn", "uabdl",
        "umlal", null, "umlsl", null, "umull", null, null, null
    };

    private Instruction threeDifferent(boolean scalar) {
        int opcode = field(12, 4);
        String mnemonic = (u ? THREE_DIFFERENT_UNSIGNED : THREE_DIFFERENT_SIGNED)[opcode];
        if (mnemonic == null) {
            return unknown();
        }
        boolean doubling = mnemonic.startsWith("sqd");
        if (scalar) {
            if (!doubling || size == 0 || size == 3) {
                return unknown();
            }
            char wide = SCALARS.charAt(size + 1);
            char narrow = SCALARS.charAt(size);
            return simd(mnemonic, Aarch64Operands.scalar(wide, rd), Aarch64Operands.scalar(narrow, rn), Aarch64Operands.scalar(narrow, rm));
        }
        if (opcode == 0b1110) {
            if (size == 1 || size == 2) {
                return unknown();
            }
            String wide = size == 0 ? "8h" : "1q";
            return simd(mnemonic + (q ? "2" : ""), vector(rd, wide), vector(rn, arrangement(size, q)), vector(rm, arrangement(size, q)));
        }
        if (size == 3 || (doubling && size == 0)) {
            return unknown();
        }
        String wide = arrangement(size + 1, true);
        String narrow = arrangement(size, q);
        String name = mnemonic + (q ? "2" : "");
        return switch (opcode) {
            case 0b0001, 0b0011 -> simd(name, vector(rd, wide), vector(rn, wide), vector(rm, narrow));
            case 0b0100, 0b0110 -> simd(name, vector(rd, narrow), vector(rn, wide), vector(rm, wide));
            default -> simd(name, vector(rd, wide), vector(rn, narrow), vector(rm, narrow));
        };
    }

    // Two-register miscellaneous

    private Instruction twoRegisterMisc(boolean scalar, boolean half) {
        int opcode = field(12, 5);
        boolean high = bit(23);
        // Bit 23 selects floating point only among the compares with zero and FABS/FNEG.
        boolean floating = opcode >= 0b11000 || opcode == 0b10110 || opcode == 0b10111
                || (opcode >= 0b01100 && opcode <= 0b01111 && high);
        if (half || floating) {
            return floatTwoRegisterMisc(scalar, half, opcode, high);
        }
        String t = arrangement(size, q);
        Register d = scalar ? Aarch64Operands.scalar(SCALARS.charAt(size), rd) : vector(rd, t);
        Register n = scalar ? Aarch64Operands.scalar(SCALARS.charAt(size), rn) : vector(rn, t);
        switch (opcode) {
            case 0b00000, 0b00001 -> {
                // REV64, REV16, REV32: elements narrower than the container.
                int container = opcode == 1 ? 1 : u ? 2 : 3;
                if (scalar || size >= container || (opcode == 1 && u)) {
                    return unknown();
                }
                return simd(opcode == 1 ? "rev16" : u ? "rev32" : "rev64", d, n);
            }
            case 0b00010, 0b00110 -> {
                if (scalar || size == 3) {
                    return unknown();
                }
                String mnemonic = (u ? "u" : "s") + (opcode == 2 ? "addlp" : "adalp");
                return simd(mnemonic, vector(rd, arrangement(size + 1, q)), n);
            }
            case 0b00011, 0b00111 -> {
                if (!scalar && size == 3 && !q) {
                    return unknown();
                }
                String mnemonic = opcode == 3 ? (u ? "usqadd" : "suqadd") : (u ? "sqneg" : "sqabs");
                return simd(mnemonic, d, n);
            }
            case 0b00100 -> {
                if (scalar || size == 3) {
                    return unknown();
                }
                return simd(u ? "clz" : "cls", d, n);
            }
            case 0b00101 -> {
                if (scalar || (size != 0 && !(u && size == 1))) {
                    return unknown();
                }
                String b = q ? "16b" : "8b";
                return simd(!u ? "cnt" : size == 0 ? "mvn" : "rbit", vector(rd, b), vector(rn, b));
            }
            case 0b01000, 0b01001, 0b01010, 0b01011 -> {
                if (scalar ? size != 3 : size == 3 && !q) {
                    return unknown();
                }
                if (opcode == 0b01010 && u) {
                    return unknown();
                }
                if (opcode == 0b01011) {
                    return simd(u ? "neg" : "abs", d, n);
                }
                String mnemonic = opcode == 0b01000 ? (u ? "cmge" : "cmgt") : opcode == 0b01001 ? (u ? "cmle" : "cmeq") : "cmlt";
                return simd(mnemonic, d, n, Immediate.decimal(0));
            }
            case 0b10010, 0b10100 -> {
                if (size == 3) {
                    return unknown();
                }
                String mnemonic = opcode == 0b10100 ? (u ? "uqxtn" : "sqxtn") : (u ? "sqxtun" : "xtn");
                if (scalar) {
                    if (mnemonic.equals("xtn")) {
                        return unknown();
                    }
                    return simd(mnemonic, Aarch64Operands.scalar(SCALARS.charAt(size), rd), Aarch64Operands.scalar(SCALARS.charAt(size + 1), rn));
                }
                return simd(mnemonic + (q ? "2" : ""), vector(rd, t), vector(rn, arrangement(size + 1, true)));
            }
            case 0b10011 -> {
                if (scalar || !u || size == 3) {
                    return unknown();
                }
                return simd("shll" + (q ? "2" : ""), vector(rd, arrangement(size + 1, true)), vector(rn, t), Immediate.decimal((8 << size)));
            }
            default -> {
                return unknown();
            }
        }
    }

    private Instruction floatTwoRegisterMisc(boolean scalar, boolean half, int opcode, boolean high) {
        // In half precision bit 22 is part of the class's encoding.
        boolean dbl = !half && bit(22);
        String t = half ? (q ? "8h" : "4h") : dbl ? "2d" : q ? "4s" : "2s";
        if (!scalar && !half && dbl && !q) {
            t = null;
        }
        char type = half ? 'h' : dbl ? 'd' : 's';
        Register d = scalar ? Aarch64Operands.scalar(type, rd) : t == null ? null : vector(rd, t);
        Register n = scalar ? Aarch64Operands.scalar(type, rn) : t == null ? null : vector(rn, t);
        String mnemonic;
        Operand suffix = null;
        // Conversions between sizes (not in half precision or scalar, except FCVTXN).
        if (!half && (opcode == 0b10110 || opcode == 0b10111)) {
            if (opcode == 0b10111) {
                if (u || high || scalar) {
                    return unknown();
                }
                String narrow = dbl ? (q ? "4s" : "2s") : (q ? "8h" : "4h");
                return simd("fcvtl" + (q ? "2" : ""), vector(rd, dbl ? "2d" : "4s"), vector(rn, narrow));
            }
            if (high) {
                // BFCVTN: single to bfloat16.
                if (u || scalar || dbl) {
                    return unknown();
                }
                return simd("bfcvtn" + (q ? "2" : ""), vector(rd, q ? "8h" : "4h"), vector(rn, "4s"));
            }
            if (u && !dbl) {
                return unknown();
            }
            if (scalar) {
                return u ? simd("fcvtxn", Aarch64Operands.scalar('s', rd), Aarch64Operands.scalar('d', rn)) : unknown();
            }
            String narrow = dbl ? (q ? "4s" : "2s") : (q ? "8h" : "4h");
            return simd((u ? "fcvtxn" : "fcvtn") + (q ? "2" : ""), vector(rd, narrow), vector(rn, dbl ? "2d" : "4s"));
        }
        if (t == null) {
            return unknown();
        }
        switch (opcode) {
            case 0b01100, 0b01101, 0b01110 -> {
                if (!high || (u && opcode == 0b01110)) {
                    return unknown();
                }
                mnemonic = opcode == 0b01100 ? (u ? "fcmge" : "fcmgt") : opcode == 0b01101 ? (u ? "fcmle" : "fcmeq") : "fcmlt";
                suffix = new Word("#0.0");
            }
            case 0b01111 -> {
                if (!high || scalar) {
                    return unknown();
                }
                mnemonic = u ? "fneg" : "fabs";
            }
            case 0b11000, 0b11001 -> {
                if (scalar) {
                    return unknown();
                }
                if (!u) {
                    mnemonic = high ? (opcode == 0b11000 ? "frintp" : "frintz") : (opcode == 0b11000 ? "frintn" : "frintm");
                } else {
                    mnemonic = high ? (opcode == 0b11000 ? null : "frinti") : (opcode == 0b11000 ? "frinta" : "frintx");
                }
            }
            case 0b11010, 0b11011, 0b11100 -> {
                String sign = u ? "u" : "s";
                if (opcode == 0b11100 && high) {
                    if (half || dbl || scalar) {
                        return unknown();
                    }
                    mnemonic = u ? "ursqrte" : "urecpe";
                } else {
                    String round = opcode == 0b11100 ? "a" : high ? (opcode == 0b11010 ? "p" : "z") : (opcode == 0b11010 ? "n" : "m");
                    mnemonic = "fcvt" + round + sign;
                }
            }
            case 0b11101 -> mnemonic = high ? (u ? "frsqrte" : "frecpe") : (u ? "ucvtf" : "scvtf");
            case 0b11110 -> {
                if (half || scalar || high) {
                    return unknown();
                }
                mnemonic = u ? "frint32x" : "frint32z";
            }
            case 0b11111 -> {
                if (high) {
                    mnemonic = u ? (scalar ? null : "fsqrt") : (scalar ? "frecpx" : null);
                } else {
                    mnemonic = half || scalar ? null : u ? "frint64x" : "frint64z";
                }
            }
            default -> mnemonic = null;
        }
        if (mnemonic == null) {
            return unknown();
        }
        return simd(mnemonic, d, n, suffix);
    }

    private Instruction acrossLanes() {
        int opcode = field(12, 5);
        if (opcode == 0b01100 || opcode == 0b01111) {
            boolean min = bit(23);
            String mnemonic = (opcode == 0b01100 ? "fmaxnmv" : "fmaxv").replace("max", min ? "min" : "max");
            if (!u) {
                if (bit(22)) {
                    return unknown();
                }
                return simd(mnemonic, Aarch64Operands.scalar('h', rd), vector(rn, q ? "8h" : "4h"));
            }
            if (bit(22) || !q) {
                return unknown();
            }
            return simd(mnemonic, Aarch64Operands.scalar('s', rd), vector(rn, "4s"));
        }
        String mnemonic = switch (opcode) {
            case 0b00011 -> u ? "uaddlv" : "saddlv";
            case 0b01010 -> u ? "umaxv" : "smaxv";
            case 0b11010 -> u ? "uminv" : "sminv";
            case 0b11011 -> u ? null : "addv";
            default -> null;
        };
        if (mnemonic == null || size == 3 || (size == 2 && !q)) {
            return unknown();
        }
        char result = SCALARS.charAt(opcode == 0b00011 ? size + 1 : size);
        return simd(mnemonic, Aarch64Operands.scalar(result, rd), vector(rn, arrangement(size, q)));
    }

    // Scalar pairwise: ADDP and the floating-point reductions of two elements.
    private Instruction pairwise() {
        int opcode = field(12, 5);
        if (opcode == 0b11011 && !u) {
            return size == 3 ? simd("addp", Aarch64Operands.scalar('d', rd), vector(rn, "2d")) : unknown();
        }
        String mnemonic = switch (opcode) {
            case 0b01100 -> bit(23) ? "fminnmp" : "fmaxnmp";
            case 0b01101 -> bit(23) ? null : "faddp";
            case 0b01111 -> bit(23) ? "fminp" : "fmaxp";
            default -> null;
        };
        if (mnemonic == null) {
            return unknown();
        }
        if (!u) {
            // Half precision.
            return bit(22) ? unknown() : simd(mnemonic, Aarch64Operands.scalar('h', rd), vector(rn, "2h"));
        }
        return bit(22) ? simd(mnemonic, Aarch64Operands.scalar('d', rd), vector(rn, "2d")) : simd(mnemonic, Aarch64Operands.scalar('s', rd), vector(rn, "2s"));
    }

    // Copies between elements and general registers

    private Instruction copy(boolean scalar) {
        int imm5 = field(16, 5);
        int imm4 = field(11, 4);
        int elementSize = Integer.numberOfTrailingZeros(imm5);
        if (elementSize > 3) {
            return unknown();
        }
        int index = imm5 >> (elementSize + 1);
        char element = SCALARS.charAt(elementSize);
        Register lane = Aarch64Operands.lane(rd, element, index);
        if (scalar) {
            if (u || imm4 != 0) {
                return unknown();
            }
            return simd("mov", Aarch64Operands.scalar(element, rd), Aarch64Operands.lane(rn, element, index));
        }
        if (u) {
            if (!q) {
                return unknown();
            }
            int source = imm4 >> elementSize;
            return simd("mov", lane, Aarch64Operands.lane(rn, element, source));
        }
        switch (imm4) {
            case 0b0000 -> {
                if (elementSize == 3 && !q) {
                    return unknown();
                }
                return simd("dup", vector(rd, arrangement(elementSize, q)), Aarch64Operands.lane(rn, element, index));
            }
            case 0b0001 -> {
                if (elementSize == 3 && !q) {
                    return unknown();
                }
                Register general = elementSize == 3 ? x(rn) : wreg(rn);
                return simd("dup", vector(rd, arrangement(elementSize, q)), general);
            }
            case 0b0011 -> {
                if (!q) {
                    return unknown();
                }
                return simd("mov", lane, (elementSize == 3 ? x(rn) : wreg(rn)));
            }
            case 0b0101 -> {
                if (elementSize >= (q ? 3 : 2)) {
                    return unknown();
                }
                return simd("smov", (q ? x(rd) : wreg(rd)), Aarch64Operands.lane(rn, element, index));
            }
            case 0b0111 -> {
                if (q != (elementSize == 3)) {
                    return unknown();
                }
                String mnemonic = elementSize >= 2 ? "mov" : "umov";
                return simd(mnemonic, (q ? x(rd) : wreg(rd)), Aarch64Operands.lane(rn, element, index));
            }
            default -> {
                return unknown();
            }
        }
    }

    private Instruction permute() {
        String mnemonic = switch (field(12, 3)) {
            case 1 -> "uzp1";
            case 2 -> "trn1";
            case 3 -> "zip1";
            case 5 -> "uzp2";
            case 6 -> "trn2";
            case 7 -> "zip2";
            default -> null;
        };
        if (mnemonic == null || (size == 3 && !q)) {
            return unknown();
        }
        String t = arrangement(size, q);
        return simd(mnemonic, vector(rd, t), vector(rn, t), vector(rm, t));
    }

    private Instruction extract() {
        int imm4 = field(11, 4);
        if (size != 0 || (!q && imm4 >= 8)) {
            return unknown();
        }
        String t = q ? "16b" : "8b";
        return simd("ext", vector(rd, t), vector(rn, t), vector(rm, t), uimm(imm4));
    }

    private Instruction tableLookup() {
        if (size != 0) {
            return unknown();
        }
        String t = q ? "16b" : "8b";
        return simd(bit(12) ? "tbx" : "tbl", vector(rd, t), list(rn, field(13, 2) + 1, "16b"), vector(rm, t));
    }

    // By element

    private Instruction indexedElement(boolean scalar) {
        int opcode = field(12, 4);
        boolean h = bit(11);
        boolean l = bit(21);
        boolean m = bit(20);
        int rm4 = field(16, 4);
        int rmFull = field(16, 5);
        String mnemonic;
        if (!u && (opcode == 0b0001 || opcode == 0b0101 || opcode == 0b1001) || u && opcode == 0b1001) {
            mnemonic = opcode == 0b0001 ? "fmla" : opcode == 0b0101 ? "fmls" : u ? "fmulx" : "fmul";
            return floatByElement(scalar, mnemonic, h, l, m, rm4, rmFull);
        }
        if (!u && (opcode == 0b0000 || opcode == 0b0100) || u && (opcode == 0b1000 || opcode == 0b1100)) {
            // FMLAL and friends: half precision elements, single accumulators.
            if (scalar || size != 2) {
                return unknown();
            }
            mnemonic = (opcode & 4) == 0 ? "fmlal" : "fmlsl";
            int index = (h ? 4 : 0) | (l ? 2 : 0) | (m ? 1 : 0);
            return simd(mnemonic + (u ? "2" : ""), vector(rd, q ? "4s" : "2s"), vector(rn, q ? "4h" : "2h"), Aarch64Operands.lane(rm4, "h", index));
        }
        if (u && (opcode & 0b1001) == 0b0001) {
            // Complex pairs: a 64-bit vector holds two of halves and none of singles.
            if (scalar || size == 0 || size == 3 || (size == 1 && !q && h) || (size == 2 && (l || !q))) {
                return unknown();
            }
            String t = arrangement(size, q);
            int index = size == 1 ? (h ? 2 : 0) | (l ? 1 : 0) : (h ? 1 : 0);
            Register element = Aarch64Operands.lane(rmFull, size == 1 ? 'h' : 's', index);
            return simd("fcmla", vector(rd, t), vector(rn, t), element, Immediate.decimal(field(13, 2) * 90));
        }
        if (opcode == 0b1110 || (opcode == 0b1111 && !u)) {
            if (scalar) {
                return unknown();
            }
            int index = (h ? 2 : 0) | (l ? 1 : 0);
            String wide = q ? "4s" : "2s";
            if (opcode == 0b1110) {
                if (size != 2) {
                    return unknown();
                }
                mnemonic = u ? "udot" : "sdot";
            } else {
                switch (size) {
                    case 0 -> mnemonic = "sudot";
                    case 2 -> mnemonic = "usdot";
                    case 1 -> {
                        return simd("bfdot", vector(rd, wide), vector(rn, q ? "8h" : "4h"), Aarch64Operands.lane(rmFull, "2h", index));
                    }
                    default -> {
                        int bfIndex = index << 1 | (m ? 1 : 0);
                        return simd(q ? "bfmlalt" : "bfmlalb", vector(rd, "4s"), vector(rn, "8h"), Aarch64Operands.lane(rm4, "h", bfIndex));
                    }
                }
            }
            return simd(mnemonic, vector(rd, wide), vector(rn, q ? "16b" : "8b"), Aarch64Operands.lane(rmFull, "4b", index));
        }
        if (size == 0 || size == 3) {
            return unknown();
        }
        int index = size == 1 ? (h ? 4 : 0) | (l ? 2 : 0) | (m ? 1 : 0) : (h ? 2 : 0) | (l ? 1 : 0);
        Register element = size == 1 ? Aarch64Operands.lane(rm4, 'h', index) : Aarch64Operands.lane(rmFull, 's', index);
        if (!u) {
            mnemonic = switch (opcode) {
                case 0b0010 -> "smlal";
                case 0b0011 -> "sqdmlal";
                case 0b0110 -> "smlsl";
                case 0b0111 -> "sqdmlsl";
                case 0b1000 -> "mul";
                case 0b1010 -> "smull";
                case 0b1011 -> "sqdmull";
                case 0b1100 -> "sqdmulh";
                case 0b1101 -> "sqrdmulh";
                default -> null;
            };
        } else {
            mnemonic = switch (opcode) {
                case 0b0000 -> "mla";
                case 0b0100 -> "mls";
                case 0b0010 -> "umlal";
                case 0b0110 -> "umlsl";
                case 0b1010 -> "umull";
                case 0b1101 -> "sqrdmlah";
                case 0b1111 -> "sqrdmlsh";
                default -> null;
            };
        }
        if (mnemonic == null) {
            return unknown();
        }
        boolean longResult = (opcode & 0b0010) == 0b0010 && opcode != 0b1111 || opcode == 0b1010 || opcode == 0b1011;
        if (scalar) {
            boolean allowed = mnemonic.startsWith("sqd") || mnemonic.startsWith("sqrd");
            if (!allowed) {
                return unknown();
            }
            char narrow = SCALARS.charAt(size);
            char result = longResult ? SCALARS.charAt(size + 1) : narrow;
            return simd(mnemonic, Aarch64Operands.scalar(result, rd), Aarch64Operands.scalar(narrow, rn), element);
        }
        if (longResult) {
            return simd(mnemonic + (q ? "2" : ""), vector(rd, arrangement(size + 1, true)), vector(rn, arrangement(size, q)), element);
        }
        String t = arrangement(size, q);
        return simd(mnemonic, vector(rd, t), vector(rn, t), element);
    }

    private Instruction floatByElement(boolean scalar, String mnemonic, boolean h, boolean l, boolean m, int rm4, int rmFull) {
        Register element;
        String t;
        char type;
        switch (size) {
            case 0 -> {
                int index = (h ? 4 : 0) | (l ? 2 : 0) | (m ? 1 : 0);
                element = Aarch64Operands.lane(rm4, 'h', index);
                t = q ? "8h" : "4h";
                type = 'h';
            }
            case 2 -> {
                element = Aarch64Operands.lane(rmFull, 's', (h ? 2 : 0) | (l ? 1 : 0));
                t = q ? "4s" : "2s";
                type = 's';
            }
            case 3 -> {
                if (l || (!scalar && !q)) {
                    return unknown();
                }
                element = Aarch64Operands.lane(rmFull, 'd', h ? 1 : 0);
                t = "2d";
                type = 'd';
            }
            default -> {
                return unknown();
            }
        }
        if (scalar) {
            return simd(mnemonic, Aarch64Operands.scalar(type, rd), Aarch64Operands.scalar(type, rn), element);
        }
        return simd(mnemonic, vector(rd, t), vector(rn, t), element);
    }

    // Immediates

    private Instruction modifiedImmediate() {
        int cmode = field(12, 4);
        boolean op = u;
        boolean o2 = bit(11);
        long imm8 = field(16, 3) << 5 | field(5, 5);
        Immediate value = uimm(imm8);
        if (o2) {
            if (cmode != 0b1111 || op) {
                return unknown();
            }
            return simd("fmov", vector(rd, q ? "8h" : "4h"), floatImmediate((int) imm8));
        }
        if ((cmode & 0b1000) == 0) {
            // 32-bit elements, shifted by 0, 8, 16 or 24.
            int shift = (cmode >> 1 & 3) * 8;
            String mnemonic = (cmode & 1) == 0 ? (op ? "mvni" : "movi") : (op ? "bic" : "orr");
            return simd(mnemonic, vector(rd, q ? "4s" : "2s"), value, shift == 0 ? null : new Shift("lsl", Immediate.decimal(shift)));
        }
        if ((cmode & 0b1100) == 0b1000) {
            int shift = (cmode >> 1 & 1) * 8;
            String mnemonic = (cmode & 1) == 0 ? (op ? "mvni" : "movi") : (op ? "bic" : "orr");
            return simd(mnemonic, vector(rd, q ? "8h" : "4h"), value, shift == 0 ? null : new Shift("lsl", Immediate.decimal(shift)));
        }
        if ((cmode & 0b1110) == 0b1100) {
            int shift = (cmode & 1) == 0 ? 8 : 16;
            return simd(op ? "mvni" : "movi", vector(rd, q ? "4s" : "2s"), value, new Shift("msl", Immediate.decimal(shift)));
        }
        if (cmode == 0b1110) {
            if (!op) {
                return simd("movi", vector(rd, q ? "16b" : "8b"), value);
            }
            long expanded = 0;
            for (int i = 0; i < 8; i++) {
                if ((imm8 >> i & 1) != 0) {
                    expanded |= 0xFFL << (8 * i);
                }
            }
            // LLVM prints these with printf's "%#016llx": zero has no prefix.
            return simd("movi", q ? vector(rd, "2d") : Aarch64Operands.scalar('d', rd), new Immediate(expanded, BYTE_MASK));
        }
        if (op && !q) {
            return unknown();
        }
        if (op) {
            return simd("fmov", vector(rd, "2d"), floatImmediate((int) imm8));
        }
        return simd("fmov", vector(rd, q ? "4s" : "2s"), floatImmediate((int) imm8));
    }

    private Instruction shiftByImmediate(boolean scalar) {
        int immh = field(19, 4);
        int shiftField = field(16, 7);
        int elementSize = 31 - Integer.numberOfLeadingZeros(immh);
        int bits = 8 << elementSize;
        int right = 2 * bits - shiftField;
        int left = shiftField - bits;
        int opcode = field(11, 5);
        String t = arrangement(elementSize, q);
        boolean doubles = elementSize == 3;
        switch (opcode) {
            case 0b00000, 0b00010, 0b00100, 0b00110, 0b01000 -> {
                if (opcode == 0b01000 && !u) {
                    return unknown();
                }
                String mnemonic = opcode == 0b01000 ? "sri"
                        : (u ? "u" : "s") + new String[] {"shr", "sra", "rshr", "rsra"}[opcode >> 1];
                // Scalar shifts and inserts only exist on 64-bit elements.
                return scalar && !doubles ? unknown() : sameShift(scalar, mnemonic, elementSize, right);
            }
            case 0b01010 -> {
                return scalar && !doubles ? unknown() : sameShift(scalar, u ? "sli" : "shl", elementSize, left);
            }
            case 0b01100, 0b01110 -> {
                if (opcode == 0b01100 && !u) {
                    return unknown();
                }
                return sameShift(scalar, opcode == 0b01100 ? "sqshlu" : u ? "uqshl" : "sqshl", elementSize, left);
            }
            case 0b10000, 0b10001, 0b10010, 0b10011 -> {
                if (doubles) {
                    return unknown();
                }
                String mnemonic;
                if (!u) {
                    mnemonic = new String[] {"shrn", "rshrn", "sqshrn", "sqrshrn"}[opcode & 3];
                } else {
                    mnemonic = new String[] {"sqshrun", "sqrshrun", "uqshrn", "uqrshrn"}[opcode & 3];
                }
                if (scalar) {
                    if (mnemonic.equals("shrn") || mnemonic.equals("rshrn")) {
                        return unknown();
                    }
                    return simd(mnemonic, Aarch64Operands.scalar(SCALARS.charAt(elementSize), rd), Aarch64Operands.scalar(SCALARS.charAt(elementSize + 1), rn), uimm(right));
                }
                return simd(mnemonic + (q ? "2" : ""), vector(rd, t), vector(rn, arrangement(elementSize + 1, true)), uimm(right));
            }
            case 0b10100 -> {
                if (scalar || doubles) {
                    return unknown();
                }
                return simd((u ? "ushll" : "sshll") + (q ? "2" : ""), vector(rd, arrangement(elementSize + 1, true)), vector(rn, t), uimm(left));
            }
            case 0b11100, 0b11111 -> {
                if (elementSize == 0) {
                    return unknown();
                }
                String mnemonic = opcode == 0b11100 ? (u ? "ucvtf" : "scvtf") : (u ? "fcvtzu" : "fcvtzs");
                return sameShift(scalar, mnemonic, elementSize, right);
            }
            default -> {
                return unknown();
            }
        }
    }

    // A shift whose source and destination have the same element size.
    private Instruction sameShift(boolean scalar, String mnemonic, int elementSize, int amount) {
        if (scalar) {
            return simd(mnemonic, Aarch64Operands.scalar(SCALARS.charAt(elementSize), rd), Aarch64Operands.scalar(SCALARS.charAt(elementSize), rn), uimm(amount));
        }
        if (elementSize == 3 && !q) {
            return unknown();
        }
        String t = arrangement(elementSize, q);
        return simd(mnemonic, vector(rd, t), vector(rn, t), uimm(amount));
    }

    // Cryptography

    private Instruction aes() {
        String mnemonic = switch (field(12, 5)) {
            case 0b00100 -> "aese";
            case 0b00101 -> "aesd";
            case 0b00110 -> "aesmc";
            case 0b00111 -> "aesimc";
            default -> null;
        };
        return mnemonic == null ? unknown() : simd(mnemonic, vector(rd, "16b"), vector(rn, "16b"));
    }

    private Instruction shaThreeRegister() {
        int opcode = field(12, 3);
        Register m = vector(rm, "4s");
        return switch (opcode) {
            case 0, 1, 2 -> simd(new String[] {"sha1c", "sha1p", "sha1m"}[opcode], Aarch64Operands.scalar('q', rd), Aarch64Operands.scalar('s', rn), m);
            case 3 -> simd("sha1su0", vector(rd, "4s"), vector(rn, "4s"), m);
            case 4, 5 -> simd(opcode == 4 ? "sha256h" : "sha256h2", Aarch64Operands.scalar('q', rd), Aarch64Operands.scalar('q', rn), m);
            case 6 -> simd("sha256su1", vector(rd, "4s"), vector(rn, "4s"), m);
            default -> unknown();
        };
    }

    private Instruction shaTwoRegister() {
        return switch (field(12, 5)) {
            case 0 -> simd("sha1h", Aarch64Operands.scalar('s', rd), Aarch64Operands.scalar('s', rn));
            case 1 -> simd("sha1su1", vector(rd, "4s"), vector(rn, "4s"));
            case 2 -> simd("sha256su0", vector(rd, "4s"), vector(rn, "4s"));
            default -> unknown();
        };
    }

    // SHA-512 and SHA-3; the SM3 and SM4 instructions sharing this space are not decoded.
    private Instruction cryptographicExtensions() {
        if ((w & 0xFFE0_B000) == 0xCE60_8000 && !bit(14)) {
            Register d2 = vector(rd, "2d");
            Register n2 = vector(rn, "2d");
            Register m2 = vector(rm, "2d");
            return switch (field(10, 2)) {
                case 0 -> simd("sha512h", Aarch64Operands.scalar('q', rd), Aarch64Operands.scalar('q', rn), m2);
                case 1 -> simd("sha512h2", Aarch64Operands.scalar('q', rd), Aarch64Operands.scalar('q', rn), m2);
                case 2 -> simd("sha512su1", d2, n2, m2);
                default -> simd("rax1", d2, n2, m2);
            };
        }
        if ((w & 0xFFFF_FC00) == 0xCEC0_8000) {
            return simd("sha512su0", vector(rd, "2d"), vector(rn, "2d"));
        }
        if ((w & 0xFFC0_8000) == 0xCE00_0000) {
            return simd(bit(21) ? "bcax" : "eor3", vector(rd, "16b"), vector(rn, "16b"), vector(rm, "16b"),
                    vector(field(10, 5), "16b"));
        }
        if ((w & 0xFFE0_0000) == 0xCE80_0000) {
            return simd("xar", vector(rd, "2d"), vector(rn, "2d"), vector(rm, "2d"), uimm(field(10, 6)));
        }
        return unknown();
    }

    // Loads and stores of structures

    private Instruction structures() {
        boolean load = bit(22);
        boolean postIndexed = bit(23);
        if (!postIndexed && rm != 0) {
            return unknown(load ? LOAD : STORE);
        }
        return bit(24) ? singleStructure(load, postIndexed) : multipleStructures(load, postIndexed);
    }

    private Instruction multipleStructures(boolean load, boolean postIndexed) {
        int opcode = field(12, 4);
        int elementSize = field(10, 2);
        InstructionKind kind = load ? LOAD : STORE;
        if (bit(21)) {
            return unknown();
        }
        int registers;
        int structure;
        switch (opcode) {
            case 0b0000 -> { registers = 4; structure = 4; }
            case 0b0010 -> { registers = 4; structure = 1; }
            case 0b0100 -> { registers = 3; structure = 3; }
            case 0b0110 -> { registers = 3; structure = 1; }
            case 0b0111 -> { registers = 1; structure = 1; }
            case 0b1000 -> { registers = 2; structure = 2; }
            case 0b1010 -> { registers = 2; structure = 1; }
            default -> {
                return unknown();
            }
        }
        if (structure > 1 && elementSize == 3 && !q) {
            return unknown();
        }
        String mnemonic = (load ? "ld" : "st") + structure;
        return of(mnemonic, kind, list(rd, registers, arrangement(elementSize, q)), address(),
                postIndex(postIndexed, registers * (q ? 16 : 8)));
    }

    private Instruction singleStructure(boolean load, boolean postIndexed) {
        int opcode = field(13, 3);
        boolean s = bit(12);
        int sizeField = field(10, 2);
        int structure = ((opcode & 1) << 1 | (bit(21) ? 1 : 0)) + 1;
        InstructionKind kind = load ? LOAD : STORE;
        if (opcode >= 6) {
            if (!load || s) {
                return unknown();
            }
            return of("ld" + structure + "r", kind, list(rd, structure, arrangement(sizeField, q)), address(),
                    postIndex(postIndexed, structure << sizeField));
        }
        int elementSize;
        int index;
        switch (opcode >> 1) {
            case 0 -> {
                elementSize = 0;
                index = (q ? 8 : 0) | (s ? 4 : 0) | sizeField;
            }
            case 1 -> {
                if ((sizeField & 1) != 0) {
                    return unknown();
                }
                elementSize = 1;
                index = (q ? 4 : 0) | (s ? 2 : 0) | sizeField >> 1;
            }
            default -> {
                if (sizeField == 0) {
                    elementSize = 2;
                    index = (q ? 2 : 0) | (s ? 1 : 0);
                } else if (sizeField == 1 && !s) {
                    elementSize = 3;
                    index = q ? 1 : 0;
                } else {
                    return unknown();
                }
            }
        }
        return of((load ? "ld" : "st") + structure, kind,
                list(rd, structure, String.valueOf(SCALARS.charAt(elementSize)), index), address(),
                postIndex(postIndexed, structure << elementSize));
    }

    // [xn]: post-indexed by the bytes transferred (Rm = 31) or a register, which
    // postIndex gives.
    private Memory address() {
        return new Memory(Aarch64Operands.xsp(rn), null, null, false);
    }

    private Operand postIndex(boolean postIndexed, int bytes) {
        return !postIndexed ? null : rm == 31 ? Immediate.decimal(bytes) : x(rm);
    }

    // Operands and helpers

    private static String arrangement(int size, boolean q) {
        return ARRANGEMENTS[size * 2 + (q ? 1 : 0)];
    }

    private static Register vector(int register, String arrangement) {
        return Aarch64Operands.vector(register, arrangement);
    }

    // "{ v1.16b, v2.16b }": consecutive registers, wrapping from v31 to v0.
    private static RegisterList list(int first, int count, String arrangement) {
        return list(first, count, arrangement, -1);
    }

    private static RegisterList list(int first, int count, String arrangement, int lane) {
        Register[] registers = new Register[count];
        for (int i = 0; i < count; i++) {
            registers[i] = vector((first + i) % 32, arrangement);
        }
        return new RegisterList(registers, lane);
    }

    private static Register x(int register) {
        return Aarch64Operands.x(register);
    }

    private static Register wreg(int register) {
        return Aarch64Operands.w(register);
    }

    // LLVM prints a byte mask with printf's "%#016llx": zero has no prefix.
    private static final Immediate.Format BYTE_MASK = (value, text) -> text.append(
            value == 0 ? "#0000000000000000" : "#0x" + String.format(Locale.ROOT, "%014x", value));

    private static Immediate uimm(long value) {
        return Immediate.hex(value);
    }

    // VFPExpandImm: sign, a 3-bit exponent and a 4-bit fraction.
    private static final Immediate.Format FLOAT = (imm8, text) -> text.append(floatText((int) imm8));
    private static final Immediate[] FLOATS = new Immediate[256];

    static {
        for (int i = 0; i < 256; i++) {
            FLOATS[i] = new Immediate(i, FLOAT);
        }
    }

    private static String floatText(int imm8) {
        int sign = imm8 >> 7;
        int exponent = (((~imm8 >> 6) & 1) << 2 | (imm8 >> 4) & 3) - 3;
        double value = (16 + (imm8 & 15)) / 16.0 * Math.pow(2, exponent);
        return String.format(Locale.ROOT, "#%.8f", sign == 1 ? -value : value);
    }

    /** The 8-bit floating point immediate {@code imm8}, written as its value: {@code #1.00000000}. */
    static Immediate floatImmediate(int imm8) {
        return FLOATS[imm8 & 0xFF];
    }

    private boolean bit(int position) {
        return ((w >>> position) & 1) == 1;
    }

    private int field(int low, int width) {
        return (w >>> low) & ((1 << width) - 1);
    }

    private Instruction simd(String mnemonic, Operand... operands) {
        return of(mnemonic, SIMD, operands);
    }

    private Instruction of(String mnemonic, InstructionKind kind, Operand... operands) {
        return Aarch64Disassembler.instruction(w, address, mnemonic, kind, OptionalLong.empty(), operands);
    }

    private Instruction unknown() {
        return unknown(SIMD);
    }

    private Instruction unknown(InstructionKind kind) {
        return Aarch64Disassembler.undecoded(w, address, kind);
    }
}
