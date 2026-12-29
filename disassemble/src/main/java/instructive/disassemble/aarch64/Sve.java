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
import java.util.OptionalLong;

/**
 * Decodes the SVE instructions C2 emits, for {@link Aarch64Disassembler}: each encoding
 * family C2 uses is decoded completely (integer and floating-point arithmetic, predicated
 * and not, compares, reductions, predicate logic and counting, while, ptrue, element
 * counts, permutes, copies and broadcasts, bitwise immediates, contiguous loads and
 * stores, gathers and scatters, and register spills). Other families (SVE2's widening and
 * narrowing arithmetic, structure loads, prefetches, first-fault register access...) come
 * back as {@code .word}, kind {@link InstructionKind#SIMD}. Data processing is SIMD, memory
 * accesses LOAD or STORE. Text follows LLVM.
 */
final class Sve {

    private static final String SIZES = "bhsd";
    private static final Word HALF = new Word("#0.5");
    private static final Word ONE = new Word("#1.0");
    private static final Word TWO = new Word("#2.0");
    private static final Word ZERO = new Word("#0.0");
    private static final String[] PATTERNS = {
        "pow2", "vl1", "vl2", "vl3", "vl4", "vl5", "vl6", "vl7", "vl8", "vl16", "vl32", "vl64", "vl128", "vl256"
    };

    private final int w;
    private final long address;
    private final int size;
    private final int rd;
    private final int rn;
    private final int rm;
    private final int pg;

    private Sve(int word, long address) {
        this.w = word;
        this.address = address;
        this.size = field(22, 2);
        this.rd = field(0, 5);
        this.rn = field(5, 5);
        this.rm = field(16, 5);
        this.pg = field(10, 3);
    }

    /** Decodes a word in the SVE encoding space (bits 28-25 = 0010). */
    static Instruction decode(int word, long address) {
        return new Sve(word, address).decode();
    }

    private Instruction decode() {
        return switch (field(29, 3)) {
            case 0b000 -> field(24, 5) == 0b00100 ? integer() : permutes();
            case 0b001 -> bit(24) ? predicatesAndImmediates() : integerCompareVectors();
            case 0b011 -> bit(24) ? floatingPoint() : unknown();
            case 0b100 -> gather32();
            case 0b101 -> contiguousLoad();
            case 0b110 -> gather64();
            case 0b111 -> store();
            default -> unknown();
        };
    }

    // 0x04: integer arithmetic

    private Instruction integer() {
        if (!bit(21)) {
            if (!bit(15)) {
                if (!bit(14)) {
                    return bit(13) ? predicatedReduction() : predicatedBinary();
                }
                return multiplyAccumulate(false);
            }
            if (bit(14)) {
                return multiplyAccumulate(true);
            }
            return bit(13) ? predicatedUnary() : predicatedShift();
        }
        int op = field(10, 6);
        if ((op & 0b111000) == 0b000000) {
            return unpredicatedAddSubtract();
        }
        if (op == 0b001100) {
            return unpredicatedLogical();
        }
        if ((op & 0b111110) == 0b001110) {
            return ternary();
        }
        if ((op & 0b111100) == 0b010000) {
            return index();
        }
        if ((op & 0b111110) == 0b010100 && !bit(11) && field(22, 2) <= 1) {
            return stackAllocation();
        }
        if ((w & 0xFFFF_FC00) == 0x0420_BC00) {
            return simd("movprfx", Aarch64Operands.z(rd, ""), Aarch64Operands.z(rn, ""));
        }
        if ((op & 0b111100) == 0b100000) {
            return wideShift();
        }
        if ((op & 0b111100) == 0b100100) {
            return unpredicatedShiftImmediate();
        }
        if ((op & 0b110000) == 0b110000) {
            return elementCount();
        }
        return unknown();
    }

    private Instruction predicatedBinary() {
        int group = field(19, 2);
        int opc = field(16, 3);
        String t = t(size);
        String mnemonic;
        switch (group) {
            case 0 -> mnemonic = switch (opc) {
                case 0 -> "add";
                case 1 -> "sub";
                case 3 -> "subr";
                default -> null;
            };
            case 1 -> mnemonic = switch (opc) {
                case 0 -> "smax";
                case 1 -> "umax";
                case 2 -> "smin";
                case 3 -> "umin";
                case 4 -> "sabd";
                case 5 -> "uabd";
                default -> null;
            };
            case 2 -> {
                mnemonic = switch (opc) {
                    case 0 -> "mul";
                    case 2 -> "smulh";
                    case 3 -> "umulh";
                    case 4 -> "sdiv";
                    case 5 -> "udiv";
                    case 6 -> "sdivr";
                    case 7 -> "udivr";
                    default -> null;
                };
                if (opc >= 4 && size < 2) {
                    return unknown();
                }
            }
            default -> mnemonic = switch (opc) {
                case 0 -> "orr";
                case 1 -> "eor";
                case 2 -> "and";
                case 3 -> "bic";
                default -> null;
            };
        }
        if (mnemonic == null) {
            return unknown();
        }
        return simd(mnemonic, z(rd, t), merging(pg), z(rd, t), z(rn, t));
    }

    private Instruction predicatedReduction() {
        int group = field(19, 2);
        int opc = field(16, 3);
        switch (group) {
            case 0 -> {
                if (opc > 1 || (opc == 0 && size == 3)) {
                    return unknown();
                }
                return simd(opc == 0 ? "saddv" : "uaddv", Aarch64Operands.scalar('d', rd), Aarch64Operands.p(pg, ""), z(rn, t(size)));
            }
            case 1 -> {
                String mnemonic = switch (opc) {
                    case 0 -> "smaxv";
                    case 1 -> "umaxv";
                    case 2 -> "sminv";
                    case 3 -> "uminv";
                    default -> null;
                };
                return mnemonic == null ? unknown() : simd(mnemonic, Aarch64Operands.scalar(SIZES.charAt(size), rd), Aarch64Operands.p(pg, ""), z(rn, t(size)));
            }
            case 2 -> {
                if ((opc & 0b110) != 0) {
                    return unknown();
                }
                return simd("movprfx", z(rd, t(size)), Aarch64Operands.p(pg, "/" + ((opc & 1) == 0 ? "z" : "m")), z(rn, t(size)));
            }
            default -> {
                String mnemonic = switch (opc) {
                    case 0 -> "orv";
                    case 1 -> "eorv";
                    case 2 -> "andv";
                    default -> null;
                };
                return mnemonic == null ? unknown() : simd(mnemonic, Aarch64Operands.scalar(SIZES.charAt(size), rd), Aarch64Operands.p(pg, ""), z(rn, t(size)));
            }
        }
    }

    private Instruction predicatedShift() {
        if (!bit(20)) {
            // By immediate: the element size is the top bit of tsz = tszh:tszl.
            int tsz = size << 2 | field(8, 2);
            if (tsz == 0) {
                return unknown();
            }
            int element = 31 - Integer.numberOfLeadingZeros(tsz);
            int bits = 8 << element;
            int amount = tsz << 3 | field(5, 3);
            String mnemonic;
            int shift;
            switch (field(16, 4)) {
                case 0b0000 -> { mnemonic = "asr"; shift = 2 * bits - amount; }
                case 0b0001 -> { mnemonic = "lsr"; shift = 2 * bits - amount; }
                case 0b0011 -> { mnemonic = "lsl"; shift = amount - bits; }
                case 0b0100 -> { mnemonic = "asrd"; shift = 2 * bits - amount; }
                case 0b0110 -> { mnemonic = "sqshl"; shift = amount - bits; }
                case 0b0111 -> { mnemonic = "uqshl"; shift = amount - bits; }
                case 0b1100 -> { mnemonic = "srshr"; shift = 2 * bits - amount; }
                case 0b1101 -> { mnemonic = "urshr"; shift = 2 * bits - amount; }
                case 0b1111 -> { mnemonic = "sqshlu"; shift = amount - bits; }
                default -> {
                    return unknown();
                }
            }
            String t = t(element);
            return simd(mnemonic, z(rd, t), merging(pg), z(rd, t), hex(shift));
        }
        int opc = field(16, 3);
        String t = t(size);
        if (!bit(19)) {
            String mnemonic = switch (opc) {
                case 0 -> "asr";
                case 1 -> "lsr";
                case 3 -> "lsl";
                case 4 -> "asrr";
                case 5 -> "lsrr";
                case 7 -> "lslr";
                default -> null;
            };
            return mnemonic == null ? unknown() : simd(mnemonic, z(rd, t), merging(pg), z(rd, t), z(rn, t));
        }
        // By wide elements.
        String mnemonic = switch (opc) {
            case 0 -> "asr";
            case 1 -> "lsr";
            case 3 -> "lsl";
            default -> null;
        };
        if (mnemonic == null || size == 3) {
            return unknown();
        }
        return simd(mnemonic, z(rd, t), merging(pg), z(rd, t), z(rn, "d"));
    }

    private static final String[] INTEGER_UNARY = {"sxtb", "uxtb", "sxth", "uxth", "sxtw", "uxtw", "abs", "neg"};
    private static final String[] BITWISE_UNARY = {"cls", "clz", "cnt", "cnot", "fabs", "fneg", "not", null};

    private Instruction predicatedUnary() {
        int group = field(19, 2);
        int opc = field(16, 3);
        String mnemonic;
        if (group == 2) {
            mnemonic = INTEGER_UNARY[opc];
            // Extensions need elements wider than what they extend.
            if (opc < 6 && size <= opc >> 1) {
                return unknown();
            }
        } else if (group == 3) {
            mnemonic = BITWISE_UNARY[opc];
            if (mnemonic != null && mnemonic.startsWith("f") && size == 0) {
                return unknown();
            }
        } else {
            return unknown();
        }
        if (mnemonic == null) {
            return unknown();
        }
        String t = t(size);
        return simd(mnemonic, z(rd, t), merging(pg), z(rn, t));
    }

    // MLA/MLS (Zda += Zn * Zm) and MAD/MSB (Zdn = Za + Zdn * Zm).
    private Instruction multiplyAccumulate(boolean multiplyAdd) {
        String t = t(size);
        boolean subtract = bit(13);
        if (multiplyAdd) {
            return simd(subtract ? "msb" : "mad", z(rd, t), merging(pg), z(rm, t), z(rn, t));
        }
        return simd(subtract ? "mls" : "mla", z(rd, t), merging(pg), z(rn, t), z(rm, t));
    }

    private Instruction unpredicatedAddSubtract() {
        String mnemonic = switch (field(10, 3)) {
            case 0 -> "add";
            case 1 -> "sub";
            case 4 -> "sqadd";
            case 5 -> "uqadd";
            case 6 -> "sqsub";
            case 7 -> "uqsub";
            default -> null;
        };
        String t = t(size);
        return mnemonic == null ? unknown() : simd(mnemonic, z(rd, t), z(rn, t), z(rm, t));
    }

    private Instruction unpredicatedLogical() {
        if (size == 1 && rn == rm) {
            return simd("mov", z(rd, "d"), z(rn, "d"));
        }
        String mnemonic = new String[] {"and", "orr", "eor", "bic"}[size];
        return simd(mnemonic, z(rd, "d"), z(rn, "d"), z(rm, "d"));
    }

    private Instruction ternary() {
        String mnemonic = switch (size << 1 | field(10, 1)) {
            case 0b000 -> "eor3";
            case 0b001 -> "bsl";
            case 0b010 -> "bcax";
            case 0b011 -> "bsl1n";
            case 0b101 -> "bsl2n";
            case 0b111 -> "nbsl";
            default -> null;
        };
        if (mnemonic == null) {
            return unknown();
        }
        return simd(mnemonic, z(rd, "d"), z(rd, "d"), z(rm, "d"), z(rn, "d"));
    }

    private Instruction index() {
        String t = t(size);
        String general = size == 3 ? "x" : "w";
        Operand start = field(10, 1) == 0 ? signedHex(signed(5, 5)) : gp(general, rn);
        Operand step = field(11, 1) == 0 ? signedHex(signed(16, 5)) : gp(general, rm);
        return simd("index", z(rd, t), start, step);
    }

    // ADDVL, ADDPL and RDVL.
    private Instruction stackAllocation() {
        Immediate imm = signedHex(signed(5, 6));
        if (size == 0 || size == 1) {
            if (bit(23)) {
                return unknown();
            }
            return simd(size == 0 ? "addvl" : "addpl", xsp(rd), xsp(rm), imm);
        }
        return unknown();
    }

    private Instruction wideShift() {
        String mnemonic = switch (field(10, 2)) {
            case 0 -> "asr";
            case 1 -> "lsr";
            case 3 -> "lsl";
            default -> null;
        };
        if (mnemonic == null || size == 3) {
            return unknown();
        }
        String t = t(size);
        return simd(mnemonic, z(rd, t), z(rn, t), z(rm, "d"));
    }

    private Instruction unpredicatedShiftImmediate() {
        int tsz = size << 2 | field(19, 2);
        if (tsz == 0) {
            return unknown();
        }
        int element = 31 - Integer.numberOfLeadingZeros(tsz);
        int bits = 8 << element;
        int amount = tsz << 3 | field(16, 3);
        String t = t(element);
        return switch (field(10, 2)) {
            case 0 -> simd("asr", z(rd, t), z(rn, t), hex(2 * bits - amount));
            case 1 -> simd("lsr", z(rd, t), z(rn, t), hex(2 * bits - amount));
            case 3 -> simd("lsl", z(rd, t), z(rn, t), hex(amount - bits));
            default -> unknown();
        };
    }

    // CNT, INC and DEC of the elements a pattern selects, into a register or a vector.
    private Instruction elementCount() {
        char element = "bhwd".charAt(size);
        Word suffix = pattern(field(5, 5), field(16, 4));
        Shift times = multiplier(field(16, 4));
        int op = field(10, 6);
        boolean decrement = bit(10);
        if (op == 0b111000 && !bit(20)) {
            return simd("cnt" + element, gp("x", rd), suffix, times);
        }
        if ((op & 0b111110) == 0b111000 && bit(20)) {
            return simd((decrement ? "dec" : "inc") + element, gp("x", rd), suffix, times);
        }
        if ((op & 0b111100) == 0b111100) {
            // Saturating, into a register: 32-bit forms (bit 20 clear) sign- or zero-extend.
            boolean unsigned = bit(10);
            boolean dec = bit(11);
            String mnemonic = (unsigned ? "uq" : "sq") + (dec ? "dec" : "inc") + element;
            if (bit(20)) {
                return simd(mnemonic, gp("x", rd), suffix, times);
            }
            return unsigned ? simd(mnemonic, gp("w", rd), suffix, times) : simd(mnemonic, gp("x", rd), gp("w", rd), suffix, times);
        }
        if (size == 0) {
            return unknown();
        }
        String t = t(size);
        if ((op & 0b111110) == 0b110000 && bit(20)) {
            return simd((decrement ? "dec" : "inc") + element, z(rd, t), suffix, times);
        }
        if ((op & 0b111100) == 0b110000 && !bit(20)) {
            boolean unsigned = bit(10);
            boolean dec = bit(11);
            return simd((unsigned ? "uq" : "sq") + (dec ? "dec" : "inc") + element, z(rd, t), suffix, times);
        }
        return unknown();
    }

    private static final Word[] PATTERN_WORDS = new Word[32];

    static {
        for (int pattern = 0; pattern < 32; pattern++) {
            PATTERN_WORDS[pattern] = new Word(pattern < PATTERNS.length ? PATTERNS[pattern]
                    : pattern == 29 ? "mul4" : pattern == 30 ? "mul3" : pattern == 31 ? "all"
                    : "#0x" + Integer.toHexString(pattern));
        }
    }

    // The pattern operand of "vl8", "all, mul #0x3": null for all elements once.
    private static Word pattern(int pattern, int imm4) {
        return imm4 == 0 && pattern == 31 ? null : PATTERN_WORDS[pattern];
    }

    // The multiplier after a pattern, "mul #0x3", or null.
    private static Shift multiplier(int imm4) {
        return imm4 == 0 ? null : new Shift("mul", hex(imm4 + 1));
    }

    // 0x05: permutes, copies and bitwise immediates

    private Instruction permutes() {
        if (field(24, 5) != 0b00101) {
            return unknown();
        }
        if ((field(21, 3) == 0b001 || field(21, 3) == 0b011) && field(13, 3) == 0b000) {
            return extract();
        }
        if (!bit(21)) {
            if (field(18, 4) == 0 && !bit(21)) {
                return bitwiseImmediate();
            }
            if (field(20, 2) == 0b01) {
                return copyImmediate();
            }
            return unknown();
        }
        int op = field(10, 6);
        if (field(14, 2) == 0b11) {
            return select();
        }
        if ((op & 0b111000) == 0b011000) {
            return permuteVectors();
        }
        if (op == 0b001000) {
            return duplicateIndexed();
        }
        if (op == 0b001100) {
            String t = t(size);
            return simd("tbl", z(rd, t), new RegisterList(new Register[] {z(rn, t)}, -1), z(rm, t));
        }
        if (op == 0b001110) {
            return switch (rm) {
                case 0b00000 -> simd("mov", z(rd, t(size)), (size == 3 ? xsp(rn) : wsp(rn)));
                case 0b10000, 0b10001, 0b10010, 0b10011 -> unpack();
                case 0b11000 -> simd("rev", z(rd, t(size)), z(rn, t(size)));
                case 0b00100 -> simd("insr", z(rd, t(size)), gp(size == 3 ? "x" : "w", rn));
                case 0b10100 -> simd("insr", z(rd, t(size)), Aarch64Operands.scalar(SIZES.charAt(size), rn));
                default -> unknown();
            };
        }
        if ((op & 0b111000) == 0b100000 && rm == 0b00000) {
            return simd("mov", z(rd, t(size)), merging(pg), Aarch64Operands.scalar(SIZES.charAt(size), rn));
        }
        if ((op & 0b111000) == 0b100000 && (rm & 0b11100) == 0b00100) {
            return reverseWithinElements();
        }
        if ((op & 0b111000) == 0b100000 && rm == 0b00001) {
            return size < 2 ? unknown() : simd("compact", z(rd, t(size)), Aarch64Operands.p(pg, ""), z(rn, t(size)));
        }
        if ((op & 0b111000) == 0b100000 && rm == 0b01100) {
            return simd("splice", z(rd, t(size)), Aarch64Operands.p(pg, ""), z(rd, t(size)), z(rn, t(size)));
        }
        if ((op & 0b111000) == 0b100000 && rm == 0b01101) {
            String t = t(size);
            return simd("splice", z(rd, t), Aarch64Operands.p(pg, ""), new RegisterList(new Register[] {z(rn, t), z((rn + 1) % 32, t)}, -1));
        }
        if ((op & 0b111000) == 0b100000 && (rm & 0b11110) == 0b00010) {
            Register scalar = Aarch64Operands.scalar(SIZES.charAt(size), rd);
            return simd(bit(16) ? "lastb" : "lasta", scalar, Aarch64Operands.p(pg, ""), z(rn, t(size)));
        }
        if ((op & 0b111000) == 0b101000 && (rm & 0b11110) == 0b00000) {
            return simd(bit(16) ? "lastb" : "lasta", gp(size == 3 ? "x" : "w", rd), Aarch64Operands.p(pg, ""), z(rn, t(size)));
        }
        if ((op & 0b111000) == 0b101000 && rm == 0b01000) {
            return simd("mov", z(rd, t(size)), merging(pg), (size == 3 ? xsp(rn) : wsp(rn)));
        }
        return unknown();
    }

    // EXT: destructive (bits 23-21 = 001) or, in SVE2, constructive from a register pair (011).
    private Instruction extract() {
        int imm = field(16, 5) << 3 | field(10, 3);
        if (field(21, 3) == 0b001) {
            return simd("ext", z(rd, "b"), z(rd, "b"), z(rn, "b"), hex(imm));
        }
        if (field(21, 3) == 0b011) {
            return simd("ext", z(rd, "b"), new RegisterList(new Register[] {z(rn, "b"), z((rn + 1) % 32, "b")}, -1), hex(imm));
        }
        return unknown();
    }

    // REVB, REVH, REVW within elements wider than the unit reversed, and RBIT.
    private Instruction reverseWithinElements() {
        int opc = field(16, 2);
        if (opc < 3 && size <= opc) {
            return unknown();
        }
        String mnemonic = new String[] {"revb", "revh", "revw", "rbit"}[opc];
        return simd(mnemonic, z(rd, t(size)), merging(pg), z(rn, t(size)));
    }

    private Instruction bitwiseImmediate() {
        long mask = Aarch64Disassembler.decodeBitMask(field(17, 1), field(5, 6), field(11, 6), 64);
        if (mask == 0) {
            return unknown();
        }
        // The narrowest element size the 64-bit pattern repeats in.
        int element = 3;
        while (element > 0 && repeats(mask, 8 << (element - 1))) {
            element--;
        }
        int bits = 8 << element;
        long value = bits == 64 ? mask : mask & ((1L << bits) - 1);
        String t = t(element);
        Immediate imm = hex(value);
        int opc = size;
        if (opc == 3) {
            // DUPM is shown as MOV unless DUP could have encoded the value.
            return simd(dupEncodable(value, bits) ? "dupm" : "mov", z(rd, t), imm);
        }
        return simd(new String[] {"orr", "eor", "and"}[opc], z(rd, t), z(rd, t), imm);
    }

    private static boolean repeats(long value, int bits) {
        long mask = (1L << bits) - 1;
        long part = value & mask;
        for (int i = bits; i < 64; i += bits) {
            if ((value >>> i & mask) != part) {
                return false;
            }
        }
        return true;
    }

    // Whether DUP's signed 8-bit immediate, optionally shifted left by 8, gives `value`.
    private static boolean dupEncodable(long value, int bits) {
        long signed = bits == 64 ? value : value << (64 - bits) >> (64 - bits);
        if (signed >= -128 && signed <= 127) {
            return true;
        }
        return bits > 8 && (signed & 0xFF) == 0 && signed >= -32768 && signed <= 32512;
    }

    private Instruction copyImmediate() {
        String t = t(size);
        int predicate = field(16, 4);
        if (field(13, 3) == 0b110) {
            if (size == 0) {
                return unknown();
            }
            return simd("fmov", z(rd, t), Aarch64Operands.p(predicate, "/m"), AdvancedSimd.floatImmediate(field(5, 8)));
        }
        if (bit(15)) {
            return unknown();
        }
        boolean merge = bit(14);
        boolean shifted = bit(13);
        if (shifted && size == 0) {
            return unknown();
        }
        return simd("mov", z(rd, t), Aarch64Operands.p(predicate, (merge ? "/m" : "/z")), shiftedImmediate(field(5, 8), shifted, size, true), lsl8(field(5, 8), shifted));
    }

    private static final Shift LSL_8 = new Shift("lsl", Immediate.decimal(8));

    // LLVM's printImm8OptLsl: an immediate shifted left by 8, at the element's width;
    // zero shifted is #0x0, lsl #8 (lsl8 gives the shift).
    private static Shift lsl8(int imm8, boolean shifted) {
        return imm8 == 0 && shifted ? LSL_8 : null;
    }

    private static Immediate shiftedImmediate(int imm8, boolean shifted, int element, boolean signed) {
        if (imm8 == 0 && shifted) {
            return hex(0);
        }
        long value = (signed ? (byte) imm8 : imm8) * (shifted ? 256L : 1L);
        int bits = 8 << element;
        long masked = bits == 64 ? value : value & ((1L << bits) - 1);
        return hex(masked);
    }

    private Instruction select() {
        String t = t(size);
        int predicate = field(10, 4);
        if (rd == rm) {
            return simd("mov", z(rd, t), Aarch64Operands.p(predicate, "/m"), z(rn, t));
        }
        return simd("sel", z(rd, t), Aarch64Operands.p(predicate, ""), z(rn, t), z(rm, t));
    }

    private Instruction permuteVectors() {
        String mnemonic = switch (field(10, 3)) {
            case 0 -> "zip1";
            case 1 -> "zip2";
            case 2 -> "uzp1";
            case 3 -> "uzp2";
            case 4 -> "trn1";
            case 5 -> "trn2";
            default -> null;
        };
        String t = t(size);
        return mnemonic == null ? unknown() : simd(mnemonic, z(rd, t), z(rn, t), z(rm, t));
    }

    private Instruction duplicateIndexed() {
        int imm = size << 5 | rm;
        int element = Integer.numberOfTrailingZeros(rm);
        if (element > 4) {
            return unknown();
        }
        int index = imm >> (element + 1);
        char type = "bhsdq".charAt(element);
        if (index == 0) {
            return simd("mov", Aarch64Operands.z(rd, type), Aarch64Operands.scalar(type, rn));
        }
        return simd("mov", Aarch64Operands.z(rd, type), Aarch64Operands.zLane(rn, type, index));
    }

    private Instruction unpack() {
        if (size == 0) {
            return unknown();
        }
        String mnemonic = (bit(17) ? "u" : "s") + "unpk" + (bit(16) ? "hi" : "lo");
        return simd(mnemonic, z(rd, t(size)), z(rn, t(size - 1)));
    }

    // 0x24: integer compares of vectors

    private Instruction integerCompareVectors() {
        String t = t(size);
        Register pd = p(field(0, 4), t);
        Register gz = zeroing(pg);
        Register zn = z(rn, t);
        boolean ne = bit(4);
        if (bit(21)) {
            // Unsigned immediate.
            int lt = field(13, 1);
            String mnemonic = new String[] {"cmphs", "cmphi", "cmplo", "cmpls"}[lt << 1 | (ne ? 1 : 0)];
            return simd(mnemonic, pd, gz, zn, hex(field(14, 7)));
        }
        int op = field(13, 3);
        if (!bit(14)) {
            String mnemonic = switch (op << 1 | (ne ? 1 : 0)) {
                case 0b0000 -> "cmphs";
                case 0b0001 -> "cmphi";
                case 0b0010 -> "cmpeq";
                case 0b0011 -> "cmpne";
                case 0b1000 -> "cmpge";
                case 0b1001 -> "cmpgt";
                case 0b1010 -> "cmpeq";
                case 0b1011 -> "cmpne";
                default -> null;
            };
            if (mnemonic == null) {
                return unknown();
            }
            boolean wide = !bit(15) && bit(13);
            if (wide && size == 3) {
                return unknown();
            }
            return simd(mnemonic, pd, gz, zn, z(rm, wide ? "d" : t));
        }
        if (size == 3) {
            return unknown();
        }
        String mnemonic = new String[] {"cmpge", "cmpgt", "cmplt", "cmple", "cmphs", "cmphi", "cmplo", "cmpls"}[
                field(15, 1) << 2 | field(13, 1) << 1 | (ne ? 1 : 0)];
        return simd(mnemonic, pd, gz, zn, z(rm, "d"));
    }

    // 0x25: predicates, while, compares with signed immediates, and arithmetic immediates

    private Instruction predicatesAndImmediates() {
        if (!bit(21)) {
            if (!bit(14)) {
                return compareSignedImmediate();
            }
            if (field(14, 2) == 0b01 && field(20, 2) == 0b00) {
                return predicateLogical();
            }
            if (field(14, 2) == 0b01 && field(16, 6) == 0b010000 && field(9, 1) == 0) {
                return breakInstruction();
            }
            if (field(14, 2) == 0b11 && field(16, 6) == 0b010000 && field(0, 5) == 0 && !bit(9) && size == 1) {
                return simd("ptest", Aarch64Operands.p(field(10, 4), ""), p(field(5, 4), "b"));
            }
            if (field(10, 12) == 0b011000_111000 && !bit(4)) {
                return simd("ptrue", p(rd & 15, t(size)), pattern(field(5, 5), 0));
            }
            if (field(10, 12) == 0b011001_111000 && !bit(4)) {
                return simd("ptrues", p(rd & 15, t(size)), pattern(field(5, 5), 0));
            }
            if ((w & 0xFFFF_FFF0) == 0x2518_E400) {
                return simd("pfalse", p(rd, "b"));
            }
            return unknown();
        }
        int op = field(10, 6);
        if ((op & 0b111100) == 0 || (op & 0b111100) == 0b000100) {
            return whileCompare();
        }
        if ((op & 0b110000) == 0b110000) {
            return arithmeticImmediate();
        }
        if (field(16, 5) == 0b00000 && field(14, 2) == 0b10 && !bit(9)) {
            return simd("cntp", gp("x", rd), Aarch64Operands.p(field(10, 4), ""), p(field(5, 4), t(size)));
        }
        if (field(17, 4) == 0b0110 && field(11, 5) == 0b10001) {
            return incrementByPredicate();
        }
        return unknown();
    }

    private Instruction compareSignedImmediate() {
        String t = t(size);
        String mnemonic = switch (field(15, 1) << 2 | field(13, 1) << 1 | field(4, 1)) {
            case 0b000 -> "cmpge";
            case 0b001 -> "cmpgt";
            case 0b010 -> "cmplt";
            case 0b011 -> "cmple";
            case 0b100 -> "cmpeq";
            case 0b101 -> "cmpne";
            default -> null;
        };
        if (mnemonic == null) {
            return unknown();
        }
        return simd(mnemonic, p(field(0, 4), t), zeroing(pg), z(rn, t), signedHex(signed(16, 5)));
    }

    private Instruction predicateLogical() {
        int pm = field(16, 4);
        int g = field(10, 4);
        int pn = field(5, 4);
        int pd = field(0, 4);
        if (bit(20)) {
            return unknown();
        }
        boolean flags = bit(22);
        int op = field(23, 1) << 2 | field(9, 1) << 1 | field(4, 1);
        String s = flags ? "s" : "";
        Register n = p(pn, "b");
        Register m = p(pm, "b");
        Register d = p(pd, "b");
        Register gz = zeroing(g);
        switch (op) {
            case 0b000 -> {
                return pn == pm ? simd("mov" + s, d, gz, n) : simd("and" + s, d, gz, n, m);
            }
            case 0b001 -> {
                return simd("bic" + s, d, gz, n, m);
            }
            case 0b010 -> {
                return pm == g ? simd("not" + s, d, gz, n) : simd("eor" + s, d, gz, n, m);
            }
            case 0b011 -> {
                if (flags) {
                    return unknown();
                }
                return pd == pm ? simd("mov", d, Aarch64Operands.p(g, "/m"), n) : simd("sel", d, Aarch64Operands.p(g, ""), n, m);
            }
            case 0b100 -> {
                return pn == pm && pn == g ? simd("mov" + s, d, n) : simd("orr" + s, d, gz, n, m);
            }
            case 0b101 -> {
                return simd("orn" + s, d, gz, n, m);
            }
            case 0b110 -> {
                return simd("nor" + s, d, gz, n, m);
            }
            default -> {
                return simd("nand" + s, d, gz, n, m);
            }
        }
    }

    // BRKA and BRKB (zeroing or merging), BRKAS and BRKBS.
    private Instruction breakInstruction() {
        boolean after = !bit(23);
        boolean flags = bit(22);
        boolean merge = bit(4);
        if (flags && merge) {
            return unknown();
        }
        String mnemonic = (after ? "brka" : "brkb") + (flags ? "s" : "");
        return simd(mnemonic, p(field(0, 4), "b"), Aarch64Operands.p(field(10, 4), (merge ? "/m" : "/z")), p(field(5, 4), "b"));
    }

    private Instruction whileCompare() {
        String mnemonic = new String[] {"whilege", "whilegt", "whilelt", "whilele", "whilehs", "whilehi", "whilelo", "whilels"}[
                field(11, 1) << 2 | field(10, 1) << 1 | field(4, 1)];
        String r = bit(12) ? "x" : "w";
        return simd(mnemonic, p(field(0, 4), t(size)), gp(r, rn), gp(r, rm));
    }

    private Instruction arithmeticImmediate() {
        String t = t(size);
        int opc = field(16, 3);
        boolean shifted = bit(13);
        int imm8 = field(5, 8);
        switch (field(19, 2)) {
            case 0b00 -> {
                String mnemonic = switch (opc) {
                    case 0 -> "add";
                    case 1 -> "sub";
                    case 3 -> "subr";
                    case 4 -> "sqadd";
                    case 5 -> "uqadd";
                    case 6 -> "sqsub";
                    case 7 -> "uqsub";
                    default -> null;
                };
                if (mnemonic == null || (shifted && size == 0)) {
                    return unknown();
                }
                return simd(mnemonic, z(rd, t), z(rd, t), shiftedImmediate(imm8, shifted, size, false), lsl8(imm8, shifted));
            }
            case 0b01 -> {
                if (shifted || opc > 3) {
                    return unknown();
                }
                boolean signed = (opc & 1) == 0;
                String mnemonic = new String[] {"smax", "umax", "smin", "umin"}[opc];
                return simd(mnemonic, z(rd, t), z(rd, t), (signed ? signedHex((byte) imm8) : hex(imm8)));
            }
            case 0b10 -> {
                if (shifted || opc != 0) {
                    return unknown();
                }
                return simd("mul", z(rd, t), z(rd, t), signedHex((byte) imm8));
            }
            default -> {
                if (opc == 0) {
                    if (shifted && size == 0) {
                        return unknown();
                    }
                    return simd("mov", z(rd, t), shiftedImmediate(imm8, shifted, size, true), lsl8(imm8, shifted));
                }
                if (opc == 1 && !shifted && size != 0) {
                    return simd("fmov", z(rd, t), AdvancedSimd.floatImmediate(imm8));
                }
                return unknown();
            }
        }
    }

    private Instruction incrementByPredicate() {
        boolean decrement = bit(16);
        int pm = field(5, 4);
        if (bit(17) || bit(9)) {
            return unknown();
        }
        if (bit(10)) {
            return unknown();
        }
        return simd(decrement ? "decp" : "incp", gp("x", rd), p(pm, t(size)));
    }

    // 0x64-0x65: floating point

    private Instruction floatingPoint() {
        if (size == 0 && field(22, 2) == 0) {
            // Half-precision only through size 01; size 00 holds other families.
            return unknown();
        }
        String t = t(size);
        if (!bit(21)) {
            int op = field(13, 3);
            if (op == 0b000 && field(10, 3) <= 7) {
                String mnemonic = switch (field(10, 3)) {
                    case 0 -> "fadd";
                    case 1 -> "fsub";
                    case 2 -> "fmul";
                    case 3 -> "ftsmul";
                    case 6 -> "frecps";
                    case 7 -> "frsqrts";
                    default -> null;
                };
                return mnemonic == null ? unknown() : simd(mnemonic, z(rd, t), z(rn, t), z(rm, t));
            }
            if (bit(14)) {
                return floatCompare();
            }
            if (op == 0b100) {
                return field(19, 2) == 0b11 ? floatImmediateArithmetic() : bit(20) ? unknown() : floatPredicatedArithmetic();
            }
            if (op == 0b001) {
                if (field(16, 5) == 0b11000) {
                    return simd("fadda", Aarch64Operands.scalar(SIZES.charAt(size), rd), Aarch64Operands.p(pg, ""), Aarch64Operands.scalar(SIZES.charAt(size), rd), z(rn, t));
                }
                if (field(18, 3) == 0b100) {
                    return floatCompareZero();
                }
                if (field(19, 2) == 0) {
                    String mnemonic = switch (field(16, 3)) {
                        case 0 -> "faddv";
                        case 4 -> "fmaxnmv";
                        case 5 -> "fminnmv";
                        case 6 -> "fmaxv";
                        case 7 -> "fminv";
                        default -> null;
                    };
                    return mnemonic == null ? unknown() : simd(mnemonic, Aarch64Operands.scalar(SIZES.charAt(size), rd), Aarch64Operands.p(pg, ""), z(rn, t));
                }
                return unknown();
            }
            if (op == 0b101) {
                return floatUnary();
            }
            return unknown();
        }
        // Multiply-add, predicated.
        String mnemonic;
        if (!bit(15)) {
            mnemonic = new String[] {"fmla", "fmls", "fnmla", "fnmls"}[field(13, 2)];
            return simd(mnemonic, z(rd, t), merging(pg), z(rn, t), z(rm, t));
        }
        mnemonic = new String[] {"fmad", "fmsb", "fnmad", "fnmsb"}[field(13, 2)];
        return simd(mnemonic, z(rd, t), merging(pg), z(rn, t), z(rm, t));
    }

    private Instruction floatPredicatedArithmetic() {
        String mnemonic = switch (field(16, 4)) {
            case 0b0000 -> "fadd";
            case 0b0001 -> "fsub";
            case 0b0010 -> "fmul";
            case 0b0011 -> "fsubr";
            case 0b0100 -> "fmaxnm";
            case 0b0101 -> "fminnm";
            case 0b0110 -> "fmax";
            case 0b0111 -> "fmin";
            case 0b1000 -> "fabd";
            case 0b1001 -> "fscale";
            case 0b1010 -> "fmulx";
            case 0b1100 -> "fdivr";
            case 0b1101 -> "fdiv";
            default -> null;
        };
        String t = t(size);
        return mnemonic == null ? unknown() : simd(mnemonic, z(rd, t), merging(pg), z(rd, t), z(rn, t));
    }

    private Instruction floatImmediateArithmetic() {
        if (field(6, 4) != 0) {
            return unknown();
        }
        boolean one = bit(5);
        int opc = field(16, 3);
        String mnemonic = new String[] {"fadd", "fsub", "fmul", "fsubr", "fmaxnm", "fminnm", "fmax", "fmin"}[opc];
        Word value = switch (opc) {
            case 0, 1, 3 -> one ? ONE : HALF;
            case 2 -> one ? TWO : HALF;
            default -> one ? ONE : ZERO;
        };
        String t = t(size);
        return simd(mnemonic, z(rd, t), merging(pg), z(rd, t), value);
    }

    private Instruction floatCompare() {
        String t = t(size);
        String mnemonic = switch (field(15, 1) << 2 | field(13, 1) << 1 | field(4, 1)) {
            case 0b000 -> "fcmge";
            case 0b001 -> "fcmgt";
            case 0b010 -> "fcmeq";
            case 0b011 -> "fcmne";
            case 0b100 -> "fcmuo";
            case 0b101 -> "facge";
            case 0b111 -> "facgt";
            default -> null;
        };
        return mnemonic == null ? unknown() : simd(mnemonic, p(field(0, 4), t), zeroing(pg), z(rn, t), z(rm, t));
    }

    private Instruction floatCompareZero() {
        String t = t(size);
        // eq (bit 17), lt (bit 16), ne (bit 4).
        String mnemonic = switch (field(16, 2) << 1 | field(4, 1)) {
            case 0b000 -> "fcmge";
            case 0b001 -> "fcmgt";
            case 0b010 -> "fcmlt";
            case 0b011 -> "fcmle";
            case 0b100 -> "fcmeq";
            case 0b110 -> "fcmne";
            default -> null;
        };
        if (mnemonic == null) {
            return unknown();
        }
        return simd(mnemonic, p(field(0, 4), t), zeroing(pg), z(rn, t), new Word("#0.0"));
    }

    // FRINT*, FRECPX, FSQRT and the conversions, by bits 23-16.
    private Instruction floatUnary() {
        int op = field(16, 8);
        String[] conversion = switch (op) {
            case 0x88 -> new String[] {"fcvt", "h", "s"};
            case 0x89 -> new String[] {"fcvt", "s", "h"};
            case 0xC8 -> new String[] {"fcvt", "h", "d"};
            case 0xC9 -> new String[] {"fcvt", "d", "h"};
            case 0xCA -> new String[] {"fcvt", "s", "d"};
            case 0xCB -> new String[] {"fcvt", "d", "s"};
            case 0x5A -> new String[] {"fcvtzs", "h", "h"};
            case 0x5B -> new String[] {"fcvtzu", "h", "h"};
            case 0x5C -> new String[] {"fcvtzs", "s", "h"};
            case 0x5D -> new String[] {"fcvtzu", "s", "h"};
            case 0x5E -> new String[] {"fcvtzs", "d", "h"};
            case 0x5F -> new String[] {"fcvtzu", "d", "h"};
            case 0x9C -> new String[] {"fcvtzs", "s", "s"};
            case 0x9D -> new String[] {"fcvtzu", "s", "s"};
            case 0xD8 -> new String[] {"fcvtzs", "s", "d"};
            case 0xD9 -> new String[] {"fcvtzu", "s", "d"};
            case 0xDC -> new String[] {"fcvtzs", "d", "s"};
            case 0xDD -> new String[] {"fcvtzu", "d", "s"};
            case 0xDE -> new String[] {"fcvtzs", "d", "d"};
            case 0xDF -> new String[] {"fcvtzu", "d", "d"};
            case 0x52 -> new String[] {"scvtf", "h", "h"};
            case 0x53 -> new String[] {"ucvtf", "h", "h"};
            case 0x54 -> new String[] {"scvtf", "h", "s"};
            case 0x55 -> new String[] {"ucvtf", "h", "s"};
            case 0x56 -> new String[] {"scvtf", "h", "d"};
            case 0x57 -> new String[] {"ucvtf", "h", "d"};
            case 0x94 -> new String[] {"scvtf", "s", "s"};
            case 0x95 -> new String[] {"ucvtf", "s", "s"};
            case 0xD0 -> new String[] {"scvtf", "d", "s"};
            case 0xD1 -> new String[] {"ucvtf", "d", "s"};
            case 0xD4 -> new String[] {"scvtf", "s", "d"};
            case 0xD5 -> new String[] {"ucvtf", "s", "d"};
            case 0xD6 -> new String[] {"scvtf", "d", "d"};
            case 0xD7 -> new String[] {"ucvtf", "d", "d"};
            default -> null;
        };
        if (conversion != null) {
            return simd(conversion[0], z(rd, conversion[1]), merging(pg), z(rn, conversion[2]));
        }
        if (size == 0) {
            return unknown();
        }
        String t = t(size);
        String mnemonic = switch (field(16, 6)) {
            case 0b000000 -> "frintn";
            case 0b000001 -> "frintp";
            case 0b000010 -> "frintm";
            case 0b000011 -> "frintz";
            case 0b000100 -> "frinta";
            case 0b000110 -> "frintx";
            case 0b000111 -> "frinti";
            case 0b001100 -> "frecpx";
            case 0b001101 -> "fsqrt";
            default -> null;
        };
        return mnemonic == null ? unknown() : simd(mnemonic, z(rd, t), merging(pg), z(rn, t));
    }

    // Loads and stores

    // LD1 (scalar plus immediate, scalar plus scalar), LDNF1, LDFF1: dtype selects the
    // memory size, sign extension and element size.
    private static final String[] CONTIGUOUS_LOADS = {
        "ld1b b", "ld1b h", "ld1b s", "ld1b d", "ld1sw d", "ld1h h", "ld1h s", "ld1h d",
        "ld1sh d", "ld1sh s", "ld1w s", "ld1w d", "ld1sb d", "ld1sb s", "ld1sb h", "ld1d d"
    };
    private static final int[] CONTIGUOUS_MEMORY_SIZES = {0, 0, 0, 0, 2, 1, 1, 1, 1, 1, 2, 2, 0, 0, 0, 3};

    private static final String[][] CONTIGUOUS_FORMS = new String[CONTIGUOUS_LOADS.length][];

    static {
        for (int i = 0; i < CONTIGUOUS_LOADS.length; i++) {
            CONTIGUOUS_FORMS[i] = CONTIGUOUS_LOADS[i].split(" ");
        }
    }

    private static final Shift MUL_VL = new Shift("mul vl", null);

    private Instruction contiguousLoad() {
        int dtype = field(21, 4);
        String[] form = CONTIGUOUS_FORMS[dtype];
        RegisterList list = list(z(rd, form[1]));
        Register predicate = zeroing(pg);
        int op = field(13, 3);
        if (op == 0b101) {
            String mnemonic = bit(20) ? form[0].replace("ld1", "ldnf1") : form[0];
            int imm = (int) signed(16, 4);
            return of(mnemonic, LOAD, list, predicate, mulVl(xsp(rn), imm));
        }
        if (op == 0b010 || op == 0b011) {
            if (op == 0b010 && rm == 31) {
                return unknown();
            }
            String mnemonic = op == 0b011 ? form[0].replace("ld1", "ldff1") : form[0];
            if (rm == 31) {
                // LDFF1 with no index register.
                return of(mnemonic, LOAD, list, predicate, memory(xsp(rn)));
            }
            int shift = CONTIGUOUS_MEMORY_SIZES[dtype];
            return of(mnemonic, LOAD, list, predicate, new Memory(xsp(rn), gp("x", rm), lsl(shift), false));
        }
        return unknown();
    }

    private static RegisterList list(Register register) {
        return new RegisterList(new Register[] {register}, -1);
    }

    private static Memory memory(Register base) {
        return new Memory(base, null, null, false);
    }

    // [base], or [base, #offset] for a non-zero offset.
    private static Memory offset(Register base, long offset) {
        return new Memory(base, offset == 0 ? null : hex(offset), null, false);
    }

    // lsl #shift, or null for 0.
    private static Shift lsl(int shift) {
        return shift == 0 ? null : new Shift("lsl", Immediate.decimal(shift));
    }

    // sxtw/uxtw, with the scale if scaled.
    private static Shift extend(String extend, boolean scaled, int msz) {
        return new Shift(extend, scaled ? Immediate.decimal(msz) : null);
    }

    // "[x0]", "[x0, #-0x3, mul vl]"
    private static Memory mulVl(Register base, long imm) {
        return imm == 0 ? memory(base) : new Memory(base, signedHex(imm), MUL_VL, false);
    }

    private Instruction gather32() {
        int msz = field(23, 2);
        // LDR of a vector or predicate register.
        if (field(22, 3) == 0b110 && field(13, 3) == 0b010) {
            return of("ldr", LOAD, Aarch64Operands.z(rd, ""), mulVl(xsp(rn), spillOffset()));
        }
        if (field(22, 3) == 0b110 && field(13, 3) == 0b000 && !bit(4)) {
            return of("ldr", LOAD, Aarch64Operands.p(field(0, 4), ""), mulVl(xsp(rn), spillOffset()));
        }
        if (bit(15) && bit(22)) {
            // LD1R*: load one element and broadcast it.
            int dtype = field(23, 2) << 2 | field(13, 2);
            String[] form = CONTIGUOUS_FORMS[dtype];
            long offset = (long) field(16, 6) << CONTIGUOUS_MEMORY_SIZES[dtype];
            return of(form[0].replace("ld1", "ld1r"), LOAD, list(z(rd, form[1])), zeroing(pg), offset(xsp(rn), offset));
        }
        if (bit(15)) {
            if (field(21, 2) == 0b01) {
                // Vector plus immediate.
                String mnemonic = gatherMnemonic(msz, bit(14), bit(13), false);
                if (mnemonic == null) {
                    return unknown();
                }
                long offset = (long) field(16, 5) << msz;
                return of(mnemonic, LOAD, list(z(rd, "s")), zeroing(pg), offset(z(rn, "s"), offset));
            }
            return unknown();
        }
        if (field(22, 3) == 0b110) {
            return unknown();
        }
        boolean scaled = bit(21);
        if (scaled && msz == 0) {
            return unknown();
        }
        String mnemonic = gatherMnemonic(msz, bit(14), bit(13), false);
        if (mnemonic == null) {
            return unknown();
        }
        Shift extend = extend(bit(22) ? "sxtw" : "uxtw", scaled, msz);
        return of(mnemonic, LOAD, list(z(rd, "s")), zeroing(pg), new Memory(xsp(rn), z(rm, "s"), extend, false));
    }

    // The signed 9-bit offset of LDR and STR of a vector or predicate, in vectors.
    private long spillOffset() {
        int imm9 = field(16, 6) << 3 | field(10, 3);
        return (imm9 << 23) >> 23;
    }

    // ld1b/ld1sb/.../ld1d, or the ldff1 forms; null for the combinations that don't exist.
    private static String gatherMnemonic(int msz, boolean unsigned, boolean firstFault, boolean doubles) {
        String size = String.valueOf("bhwd".charAt(msz));
        String base = firstFault ? "ldff1" : "ld1";
        if (msz == 3) {
            return doubles && unsigned ? base + "d" : null;
        }
        if (msz == 2 && !unsigned) {
            return doubles ? base + "sw" : null;
        }
        return base + (unsigned ? "" : "s") + size;
    }

    private Instruction gather64() {
        int msz = field(23, 2);
        String mnemonic = gatherMnemonic(msz, bit(14), bit(13), true);
        if (mnemonic == null) {
            return unknown();
        }
        RegisterList list = list(z(rd, "d"));
        Register predicate = zeroing(pg);
        int form = field(21, 2);
        if (bit(15)) {
            switch (form) {
                case 0b01 -> {
                    long offset = (long) field(16, 5) << msz;
                    return of(mnemonic, LOAD, list, predicate, offset(z(rn, "d"), offset));
                }
                case 0b10 -> {
                    return of(mnemonic, LOAD, list, predicate, new Memory(xsp(rn), z(rm, "d"), null, false));
                }
                case 0b11 -> {
                    if (msz == 0) {
                        return unknown();
                    }
                    return of(mnemonic, LOAD, list, predicate, new Memory(xsp(rn), z(rm, "d"), lsl(msz), false));
                }
                default -> {
                    return unknown();
                }
            }
        }
        boolean scaled = bit(21);
        if (scaled && msz == 0) {
            return unknown();
        }
        Shift extend = extend(bit(22) ? "sxtw" : "uxtw", scaled, msz);
        return of(mnemonic, LOAD, list, predicate, new Memory(xsp(rn), z(rm, "d"), extend, false));
    }

    private Instruction store() {
        int msz = field(23, 2);
        int op = field(13, 3);
        if (field(22, 3) == 0b110 && op == 0b010) {
            return of("str", STORE, Aarch64Operands.z(rd, ""), mulVl(xsp(rn), spillOffset()));
        }
        if (field(22, 3) == 0b110 && op == 0b000 && !bit(4)) {
            return of("str", STORE, Aarch64Operands.p(field(0, 4), ""), mulVl(xsp(rn), spillOffset()));
        }
        String mnemonic = "st1" + "bhwd".charAt(msz);
        Register source = Aarch64Operands.p(pg, "");
        int elements = field(21, 2);
        switch (op) {
            case 0b111 -> {
                if (bit(20) || elements < msz) {
                    return unknown();
                }
                return of(mnemonic, STORE, list(z(rd, t(elements))), source, mulVl(xsp(rn), signed(16, 4)));
            }
            case 0b010 -> {
                if (elements < msz || rm == 31) {
                    return unknown();
                }
                return of(mnemonic, STORE, list(z(rd, t(elements))), source,
                        new Memory(xsp(rn), gp("x", rm), lsl(msz), false));
            }
            case 0b101 -> {
                switch (elements) {
                    case 0b00 -> {
                        return of(mnemonic, STORE, list(z(rd, "d")), source, new Memory(xsp(rn), z(rm, "d"), null, false));
                    }
                    case 0b01 -> {
                        if (msz == 0) {
                            return unknown();
                        }
                        return of(mnemonic, STORE, list(z(rd, "d")), source,
                                new Memory(xsp(rn), z(rm, "d"), lsl(msz), false));
                    }
                    case 0b10, 0b11 -> {
                        boolean doubles = elements == 0b10;
                        if (!doubles && msz == 3) {
                            return unknown();
                        }
                        long offset = (long) field(16, 5) << msz;
                        String type = doubles ? "d" : "s";
                        return of(mnemonic, STORE, list(z(rd, type)), source, offset(z(rn, type), offset));
                    }
                    default -> {
                        return unknown();
                    }
                }
            }
            case 0b100, 0b110 -> {
                String extend = bit(14) ? "sxtw" : "uxtw";
                boolean doubles = elements <= 0b01;
                boolean scaled = (elements & 1) == 1;
                if ((scaled && msz == 0) || (!doubles && msz == 3)) {
                    return unknown();
                }
                String type = doubles ? "d" : "s";
                return of(mnemonic, STORE, list(z(rd, type)), source,
                        new Memory(xsp(rn), z(rm, type), extend(extend, scaled, msz), false));
            }
            default -> {
                return unknown();
            }
        }
    }

    // Operands and helpers

    private static final String[] TYPES = {"b", "h", "s", "d"};

    private static String t(int size) {
        return TYPES[size];
    }

    private static Register z(int register, String type) {
        return Aarch64Operands.z(register, type);
    }

    private static Register p(int register, String type) {
        return Aarch64Operands.predicate(register, type);
    }

    private static Register merging(int predicate) {
        return Aarch64Operands.p(predicate, "/m");
    }

    private static Register zeroing(int predicate) {
        return Aarch64Operands.p(predicate, "/z");
    }

    private static Register gp(String width, int register) {
        return Aarch64Operands.general(width, register);
    }

    private static Register xsp(int register) {
        return Aarch64Operands.xsp(register);
    }

    private static Register wsp(int register) {
        return Aarch64Operands.wsp(register);
    }

    private static Immediate hex(long value) {
        return Immediate.hex(value);
    }

    private static Immediate signedHex(long value) {
        return Immediate.signedHex(value);
    }

    private boolean bit(int position) {
        return ((w >>> position) & 1) == 1;
    }

    private int field(int low, int width) {
        return (w >>> low) & ((1 << width) - 1);
    }

    private long signed(int low, int width) {
        return ((long) field(low, width) << (64 - width)) >> (64 - width);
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
