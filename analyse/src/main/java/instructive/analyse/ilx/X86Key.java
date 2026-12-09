package instructive.analyse.ilx;

import java.io.ByteArrayOutputStream;

/**
 * The canonical x86-64 key of ILX §3.2: an instruction's bytes to a 32-bit key (opcode, map,
 * encoding class, prefixes, W, L, ModRM's register/memory form, reg and rm fields, addressing
 * structure, EVEX broadcast and masking) plus the full register numbers the predicates
 * (§4.4) compare. Amended: bit 20 says whether a memory operand has a displacement (LLVM costs
 * {@code lea r, [b]} apart from {@code [b + d]}), not whether there was a 67 prefix, which is
 * ignored like a segment override; EVEX.z is in the lock bit, as EVEX can't be locked. {@link #encode} goes the other way, giving canonical bytes for a key, so a
 * decode DAG can be derived by enumerating keys.
 *
 * <p>Whether an opcode has a ModRM byte comes from a 768-byte bitmap ({@code MRMP}, §6.6):
 * bit {@code (class * 8 + map) * 256 + opcode}.
 */
public final class X86Key {
    /** What {@link #canonicalise} returns for bytes it can't key (§3.2.2: UNKNOWN). */
    public static final long UNKNOWN = Long.MIN_VALUE;
    public static final int MRMP_SIZE = 768;

    static final int LEGACY = 0;
    static final int VEX = 1;
    static final int EVEX = 2;

    // Displacements in canonical bytes, and immediates by default.
    private static final int FILLER = 0x10;

    private X86Key() {}

    /** The key of a canonicalised instruction (its low 32 bits). */
    public static int key(long canonical) {
        return (int) canonical;
    }

    /** ModRM.reg with REX.R/VEX.R/EVEX.R and R′: 0..31. */
    public static int regFull(long canonical) {
        return (int) (canonical >>> 32) & 31;
    }

    /** ModRM.rm with B (and EVEX.X for registers): 0..31. */
    public static int rmFull(long canonical) {
        return (int) (canonical >>> 37) & 31;
    }

    /** VEX/EVEX vvvv (with V′), un-inverted: 0 without one. */
    public static int vvvvFull(long canonical) {
        return (int) (canonical >>> 42) & 31;
    }

    /** Whether the key is of a register form (ModRM.mod == 3). */
    public static boolean regForm(int key) {
        return (key >>> 21 & 1) != 0;
    }

    /** The predicates of x86 leaves (§4.4): 1 to {@value}. */
    public static final int PREDICATES = 6;

    /**
     * x86 predicate {@code p} (§4.4) of a canonicalised instruction: 1, register form and reg
     * == rm; 2, register form and vvvv == rm; 3, VEX/EVEX and reg == vvvv; 4, register form,
     * VEX/EVEX and all three equal; 5, any of 1-3; 6, as 5, after which 4 takes the
     * alternate's alternate if it has one (§4.4: the only chained predicate). Zeroing idioms and their relatives
     * ({@code xor eax, eax}, {@code vpxor xmm0, xmm0, xmm0}) cost differently, and LLVM's
     * models give some instructions a cost of their own only when no register repeats.
     * Registers an instruction doesn't use read as 0 (vvvv, if not VEX/EVEX: never compared).
     */
    public static boolean predicate(int p, long canonical) {
        int key = key(canonical);
        boolean regForm = regForm(key);
        boolean vex = (key >>> 11 & 3) != LEGACY;
        int reg = regFull(canonical);
        int rm = rmFull(canonical);
        int vvvv = vvvvFull(canonical);
        return switch (p) {
            case 1 -> regForm && reg == rm;
            case 2 -> regForm && vex && vvvv == rm;
            case 3 -> vex && reg == vvvv;
            case 4 -> regForm && vex && reg == rm && rm == vvvv;
            case 5, 6 -> regForm && reg == rm || vex && (reg == vvvv || regForm && vvvv == rm);
            default -> false;
        };
    }

    static boolean hasModRm(byte[] mrmp, int encodingClass, int map, int opcode) {
        int bit = (encodingClass * 8 + map) * 256 + opcode;
        return (mrmp[bit >>> 3] >>> (bit & 7) & 1) != 0;
    }

    private static int at(long low, long high, int i) {
        return (int) ((i < 8 ? low >>> (8 * i) : high >>> (8 * (i - 8))) & 0xFF);
    }

    private static boolean legacyPrefix(int b) {
        return b == 0xF0 || b == 0xF2 || b == 0xF3 || b == 0x66 || b == 0x67
                || b == 0x2E || b == 0x36 || b == 0x3E || b == 0x26 || b == 0x64 || b == 0x65;
    }

    /**
     * The key and register numbers of the instruction in the first {@code length} (at most 16)
     * bytes of {@code low} and {@code high} (little-endian, as {@code Instruction} holds them),
     * or {@link #UNKNOWN}: §3.2.2.
     */
    public static long canonicalise(long low, long high, int length, byte[] mrmp) {
        length = Math.min(length, 16);
        int p = 0;
        boolean lock = false;
        boolean has66 = false;
        int rep = 0;
        boolean rex = false;
        int w = 0;
        int r = 0;
        int x = 0;
        int b = 0;
        while (true) {
            if (p >= length) {
                return UNKNOWN;
            }
            int prefix = at(low, high, p);
            if (prefix == 0xF0) {
                lock = true;
            } else if (prefix == 0xF2) {
                rep = 2;
            } else if (prefix == 0xF3) {
                rep = 1;
            } else if (prefix == 0x66) {
                has66 = true;
            } else if (legacyPrefix(prefix)) {
                // A segment override or address size: ignored.
            } else if ((prefix & 0xF0) == 0x40) {
                if (p + 1 < length && (legacyPrefix(at(low, high, p + 1)) || (at(low, high, p + 1) & 0xF0) == 0x40)) {
                    p++;  // a REX before a legacy prefix or another REX is discarded
                    continue;
                }
                rex = true;
                w = prefix >>> 3 & 1;
                r = prefix >>> 2 & 1;
                x = prefix >>> 1 & 1;
                b = prefix & 1;
                p++;
                break;
            } else {
                break;
            }
            p++;
        }
        if (p >= length) {
            return UNKNOWN;
        }
        int encodingClass = LEGACY;
        int map = 0;
        int l = 0;
        int vvvv = 0;
        int rPrime = 0;
        int vPrime = 0;
        int evexB = 0;
        int aaa = 0;
        int z = 0;
        int opcode = at(low, high, p);
        if (opcode == 0xC5 || opcode == 0xC4 || opcode == 0x62) {
            if (has66 || rep != 0 || rex) {
                return UNKNOWN;
            }
            int pp;
            if (opcode == 0xC5) {
                if (p + 2 >= length) {
                    return UNKNOWN;
                }
                int b1 = at(low, high, p + 1);
                encodingClass = VEX;
                map = 1;
                r = ~b1 >>> 7 & 1;
                vvvv = ~b1 >>> 3 & 0xF;
                l = b1 >>> 2 & 1;
                pp = b1 & 3;
                p += 2;
            } else if (opcode == 0xC4) {
                if (p + 3 >= length) {
                    return UNKNOWN;
                }
                int b1 = at(low, high, p + 1);
                int b2 = at(low, high, p + 2);
                encodingClass = VEX;
                r = ~b1 >>> 7 & 1;
                x = ~b1 >>> 6 & 1;
                b = ~b1 >>> 5 & 1;
                map = b1 & 0x1F;
                if (map < 1 || map > 3) {
                    return UNKNOWN;
                }
                w = b2 >>> 7 & 1;
                vvvv = ~b2 >>> 3 & 0xF;
                l = b2 >>> 2 & 1;
                pp = b2 & 3;
                p += 3;
            } else {
                if (p + 4 >= length) {
                    return UNKNOWN;
                }
                int p0 = at(low, high, p + 1);
                int p1 = at(low, high, p + 2);
                int p2 = at(low, high, p + 3);
                encodingClass = EVEX;
                r = ~p0 >>> 7 & 1;
                x = ~p0 >>> 6 & 1;
                b = ~p0 >>> 5 & 1;
                rPrime = ~p0 >>> 4 & 1;
                map = p0 & 0xF;
                if (map != 1 && map != 2 && map != 3 && map != 5 && map != 6) {
                    return UNKNOWN;
                }
                w = p1 >>> 7 & 1;
                vvvv = ~p1 >>> 3 & 0xF;
                pp = p1 & 3;
                l = p2 >>> 5 & 3;
                evexB = p2 >>> 4 & 1;
                vPrime = ~p2 >>> 3 & 1;
                aaa = p2 & 7;
                z = p2 >>> 7;
                if (lock) {
                    return UNKNOWN;  // #UD; the lock bit is EVEX.z
                }
                p += 4;
            }
            has66 = pp == 1;
            rep = pp == 2 ? 1 : pp == 3 ? 2 : 0;
            opcode = at(low, high, p);
        } else if (opcode == 0x0F) {
            if (p + 1 >= length) {
                return UNKNOWN;
            }
            int next = at(low, high, p + 1);
            if (next == 0x0F) {
                return UNKNOWN;  // 3DNow!
            }
            if (next == 0x38 || next == 0x3A) {
                if (p + 2 >= length) {
                    return UNKNOWN;
                }
                map = next == 0x38 ? 2 : 3;
                p += 2;
            } else {
                map = 1;
                p += 1;
            }
            opcode = at(low, high, p);
        }
        p++;
        int regForm = 0;
        int reg = 0;
        int rm = 0;
        int addr = 0;
        int disp = 0;
        if (hasModRm(mrmp, encodingClass, map, opcode)) {
            if (p >= length) {
                return UNKNOWN;
            }
            int modrm = at(low, high, p);
            int mod = modrm >>> 6;
            reg = modrm >>> 3 & 7;
            rm = modrm & 7;
            if (mod == 3) {
                regForm = 1;
            } else if (rm == 4) {
                if (p + 1 >= length) {
                    return UNKNOWN;
                }
                int sib = at(low, high, p + 1);
                int base = sib & 7;
                int index = sib >>> 3 & 7;
                addr = base == 5 && mod == 0 ? 3 : index == 4 && x == 0 ? 1 : 2;
            } else {
                addr = rm == 5 && mod == 0 ? 3 : 1;
            }
            disp = mod == 1 || mod == 2 || addr == 3 ? 1 : 0;
        }
        long key = opcode | map << 8 | encodingClass << 11 | (has66 ? 1 : 0) << 13 | rep << 14 | w << 16 | l << 17
                | (lock ? 1 : 0) << 19 | z << 19 | disp << 20 | regForm << 21 | reg << 22 | rm << 25 | addr << 28
                | evexB << 30 | (aaa != 0 ? 1 : 0) << 31;
        int regFull = reg | r << 3 | rPrime << 4;
        int rmFull = rm | b << 3 | (encodingClass == EVEX && regForm == 1 ? x << 4 : 0);
        int vvvvFull = encodingClass == LEGACY ? 0 : vvvv | vPrime << 4;
        return key & 0xFFFF_FFFFL | (long) regFull << 32 | (long) rmFull << 37 | (long) vvvvFull << 42;
    }

    /**
     * Canonical bytes with {@code key}, or null if no instruction has it (fields that can't go
     * together, such as a VEX key with a lock or a memory form without an addressing mode).
     * Register numbers are the given ones where the encoding holds them; a memory operand is
     * {@code [base + disp8]}, {@code [rbx + 8*rcx + disp8]}, {@code [rip + disp32]} or
     * {@code [disp32]}; displacements and immediates are filled with 0x10 bytes, enough for
     * any immediate. Whether the bytes decode as an instruction with this key is for the
     * caller to check, with {@link #canonicalise}.
     */
    public static byte[] encode(int key, int regFull, int rmFull, int vvvvFull, byte[] mrmp) {
        return encode(key, regFull, rmFull, vvvvFull, mrmp, FILLER);
    }

    /**
     * {@link #encode(int, int, int, int, byte[])} with immediates filled with {@code immediate}
     * bytes: some immediates are part of the mnemonic ({@code vcmpeqps} is {@code vcmpps}
     * with 0).
     */
    public static byte[] encode(int key, int regFull, int rmFull, int vvvvFull, byte[] mrmp, int immediate) {
        int opcode = key & 0xFF;
        int map = key >>> 8 & 7;
        int encodingClass = key >>> 11 & 3;
        boolean has66 = (key >>> 13 & 1) != 0;
        int rep = key >>> 14 & 3;
        int w = key >>> 16 & 1;
        int l = key >>> 17 & 3;
        boolean lock = (key >>> 19 & 1) != 0;
        boolean disp = (key >>> 20 & 1) != 0;
        boolean regForm = (key >>> 21 & 1) != 0;
        int reg = key >>> 22 & 7;
        int rm = key >>> 25 & 7;
        int addr = key >>> 28 & 3;
        int evexB = key >>> 30 & 1;
        boolean masked = (key >>> 31 & 1) != 0;
        if (encodingClass == 3 || rep == 3) {
            return null;
        }
        if (encodingClass == LEGACY && (map > 3 || l != 0 || evexB != 0 || masked)) {
            return null;
        }
        if (encodingClass == VEX && (map < 1 || map > 3 || l > 1 || evexB != 0 || masked)) {
            return null;
        }
        if (encodingClass == EVEX && (map == 0 || map == 4 || map == 7)) {
            return null;
        }
        // EVEX can't be locked: its lock bit is EVEX.z.
        boolean zeroing = encodingClass == EVEX && lock;
        if (zeroing) {
            lock = false;
        }
        if (encodingClass != LEGACY && has66 && rep != 0) {
            return null;  // pp holds one of them
        }
        boolean modrm = hasModRm(mrmp, encodingClass, map, opcode);
        if (!modrm && (key >>> 20 & 0x3FF) != 0) {
            return null;
        }
        if (modrm && (regForm ? addr != 0 || disp : addr == 0 || addr == 2 && rm != 4 || addr == 3 && (!disp || rm != 4 && rm != 5)
                || addr == 1 && !disp && rm == 5)) {
            return null;  // [rbp] with no displacement is [rip + disp32]
        }
        if (modrm && regForm && ((regFull & 7) != reg || (rmFull & 7) != rm)) {
            throw new IllegalArgumentException("register numbers don't match the key's fields");
        }
        int r = modrm ? regFull >>> 3 & 1 : 0;
        int rPrime = modrm ? regFull >>> 4 & 1 : 0;
        int b = modrm && regForm ? rmFull >>> 3 & 1 : 0;
        int x = encodingClass == EVEX && modrm && regForm ? rmFull >>> 4 & 1 : 0;
        int vvvv = vvvvFull & 0xF;
        int vPrime = vvvvFull >>> 4 & 1;
        int pp = has66 ? 1 : rep == 1 ? 2 : rep == 2 ? 3 : 0;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (lock) {
            out.write(0xF0);
        }
        if (encodingClass == LEGACY) {
            if (has66) {
                out.write(0x66);
            }
            if (rep != 0) {
                out.write(rep == 1 ? 0xF3 : 0xF2);
            }
            if ((w | r | b) != 0) {
                out.write(0x40 | w << 3 | r << 2 | b);
            }
            if (map >= 1) {
                out.write(0x0F);
            }
            if (map == 2) {
                out.write(0x38);
            } else if (map == 3) {
                out.write(0x3A);
            }
        } else if (encodingClass == VEX) {
            out.write(0xC4);
            out.write((~r & 1) << 7 | 1 << 6 | (~b & 1) << 5 | map);
            out.write(w << 7 | (~vvvv & 0xF) << 3 | l << 2 | pp);
        } else {
            out.write(0x62);
            out.write((~r & 1) << 7 | (~x & 1) << 6 | (~b & 1) << 5 | (~rPrime & 1) << 4 | map);
            out.write(w << 7 | (~vvvv & 0xF) << 3 | 1 << 2 | pp);
            out.write((zeroing ? 0x80 : 0) | l << 5 | evexB << 4 | (~vPrime & 1) << 3 | (masked ? 1 : 0));
        }
        out.write(opcode);
        if (modrm) {
            if (regForm) {
                out.write(0xC0 | reg << 3 | rm);
            } else if (addr == 1) {
                out.write((disp ? 0x40 : 0) | reg << 3 | rm);  // [base + disp8] or [base]
                if (rm == 4) {
                    out.write(0x24);  // SIB: no index, base rsp
                }
                if (disp) {
                    out.write(FILLER);
                }
            } else if (addr == 2) {
                out.write((disp ? 0x40 : 0) | reg << 3 | 4);
                out.write(0xCB);  // SIB: 8 * rcx + rbx
                if (disp) {
                    out.write(FILLER);
                }
            } else {
                out.write(reg << 3 | rm);  // mod 0: [rip + disp32], or SIB [disp32]
                if (rm == 4) {
                    out.write(0x25);
                }
                out.write(new byte[] {FILLER, 0, 0, 0}, 0, 4);
            }
        }
        for (int i = 0; i < 8; i++) {
            out.write(immediate);  // immediates, if any
        }
        return out.toByteArray();
    }
}
