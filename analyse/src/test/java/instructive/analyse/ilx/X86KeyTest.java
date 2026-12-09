package instructive.analyse.ilx;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HexFormat;
import org.junit.jupiter.api.Test;

class X86KeyTest {
    // ModRM after mov (89, 8b), cmpxchg (0F B1) and VEX/EVEX 0F EF (vpxor).
    static final byte[] MRMP = mrmp(new int[][] {{0, 0, 0x89}, {0, 0, 0x8b}, {0, 1, 0xb1}, {1, 1, 0xef}, {2, 1, 0xef}});

    static byte[] mrmp(int[][] opcodes) {
        byte[] mrmp = new byte[X86Key.MRMP_SIZE];
        for (int[] opcode : opcodes) {
            int bit = (opcode[0] * 8 + opcode[1]) * 256 + opcode[2];
            mrmp[bit >>> 3] |= (byte) (1 << (bit & 7));
        }
        return mrmp;
    }

    static long canonicalise(String hex) {
        byte[] bytes = HexFormat.of().parseHex(hex);
        long low = 0;
        long high = 0;
        for (int i = 0; i < bytes.length; i++) {
            if (i < 8) {
                low |= (bytes[i] & 0xFFL) << (8 * i);
            } else {
                high |= (bytes[i] & 0xFFL) << (8 * (i - 8));
            }
        }
        return X86Key.canonicalise(low, high, bytes.length, MRMP);
    }

    private static int field(int key, int shift, int width) {
        return key >>> shift & ((1 << width) - 1);
    }

    @Test
    void keysLegacyInstructions() {
        // mov rax, qword ptr [rbx + 0x8]
        int key = X86Key.key(canonicalise("488b4308"));
        assertEquals(0x8b, field(key, 0, 8));
        assertEquals(0, field(key, 8, 3));   // map
        assertEquals(0, field(key, 11, 2));  // legacy
        assertEquals(1, field(key, 16, 1));  // W
        assertFalse(X86Key.regForm(key));
        assertEquals(3, field(key, 25, 3));  // rm: rbx
        assertEquals(1, field(key, 28, 2));  // base + disp
        assertEquals(1, field(key, 20, 1));  // a displacement
        // mov rax, qword ptr [rbx]: none; an address-size prefix changes nothing.
        assertEquals(key & ~(1 << 20), X86Key.key(canonicalise("488b03")));
        assertEquals(key, X86Key.key(canonicalise("67488b4308")));
        // mov r8, qword ptr [rbx + 8*rcx]: an index, and REX.R in the full reg.
        long indexed = canonicalise("4c8b04cb");
        assertEquals(2, field(X86Key.key(indexed), 28, 2));
        assertEquals(8, X86Key.regFull(indexed));
        // mov eax, dword ptr [rip + 0x10]
        assertEquals(3, field(X86Key.key(canonicalise("8b0510000000")), 28, 2));
        // lock cmpxchg qword ptr [rdx], rcx
        int cmpxchg = X86Key.key(canonicalise("f0480fb10a"));
        assertEquals(0xb1, field(cmpxchg, 0, 8));
        assertEquals(1, field(cmpxchg, 8, 3));
        assertEquals(1, field(cmpxchg, 19, 1));
        // A REX before a legacy prefix is discarded: mov ax, ax has no W.
        int discarded = X86Key.key(canonicalise("486689c0"));
        assertEquals(0, field(discarded, 16, 1));
        assertEquals(1, field(discarded, 13, 1));
        // mov eax, eax and mov r8d, eax: reg == rm only for the first.
        assertTrue(X86Key.predicate(1, canonicalise("89c0")));
        assertFalse(X86Key.predicate(1, canonicalise("4189c0")));
        assertTrue(X86Key.predicate(1, canonicalise("4589c0")));
        assertFalse(X86Key.predicate(3, canonicalise("89c0")));  // no vvvv
    }

    @Test
    void keysVexAndEvexInstructions() {
        // vpxor xmm0, xmm0, xmm0: every predicate holds.
        long zero = canonicalise("c5f9efc0");
        int key = X86Key.key(zero);
        assertEquals(0xef, field(key, 0, 8));
        assertEquals(1, field(key, 8, 3));
        assertEquals(1, field(key, 11, 2));
        assertEquals(1, field(key, 13, 1));  // pp = 66
        assertTrue(X86Key.regForm(key));
        for (int p = 1; p <= X86Key.PREDICATES; p++) {
            assertTrue(X86Key.predicate(p, zero), "predicate " + p);
        }
        // vpxor xmm0, xmm0, xmm8: only reg == vvvv.
        long other = canonicalise("c4c179efc0");
        assertEquals(8, X86Key.rmFull(other));
        assertFalse(X86Key.predicate(1, other));
        assertFalse(X86Key.predicate(2, other));
        assertTrue(X86Key.predicate(3, other));
        assertFalse(X86Key.predicate(4, other));
        // vpxord zmm1 {k1}, zmm2, zmm1: EVEX, L'L = 2, masked; vvvv == rm.
        long evex = canonicalise("62f16d49efc9");
        int evexKey = X86Key.key(evex);
        assertEquals(2, field(evexKey, 11, 2));
        assertEquals(2, field(evexKey, 17, 2));
        assertEquals(1, field(evexKey, 31, 1));
        assertEquals(2, X86Key.vvvvFull(evex));
        assertTrue(X86Key.predicate(1, evex));
        assertFalse(X86Key.predicate(2, evex));
        assertEquals(0, field(evexKey, 19, 1));
        // The same with {z}: EVEX.z in the lock bit.
        int zeroing = X86Key.key(canonicalise("62f16dc9efc9"));
        assertEquals(evexKey | 1 << 19, zeroing);
        assertEquals(X86Key.UNKNOWN, canonicalise("f062f16dc9efc9"));
    }

    @Test
    void rejectsWhatHasNoKey() {
        assertEquals(X86Key.UNKNOWN, canonicalise("66c5f9efc0"));  // 66 before VEX
        assertEquals(X86Key.UNKNOWN, canonicalise("488b"));        // ModRM missing
        assertEquals(X86Key.UNKNOWN, canonicalise("0f0fc0"));      // 3DNow!
        assertEquals(X86Key.UNKNOWN, canonicalise("6666"));        // prefixes only
    }

    @Test
    void encodesKeysBackToBytes() {
        for (String hex : new String[] {"488b4308", "488b03", "4c8b0ccb", "4c8b04cb", "8b0510000000", "f0480fb10a", "c5f9efc0", "c4c179efc0",
                "62f16d49efc9", "62f16dc9efc9", "4589c0"}) {
            long canonical = canonicalise(hex);
            int key = X86Key.key(canonical);
            int rm = X86Key.regForm(key) ? X86Key.rmFull(canonical) : key >>> 25 & 7;
            byte[] bytes = X86Key.encode(key, X86Key.regFull(canonical), rm, X86Key.vvvvFull(canonical), MRMP);
            assertNotNull(bytes, hex);
            long back = canonicalise(HexFormat.of().formatHex(bytes, 0, Math.min(bytes.length, 16)));
            assertEquals(key, X86Key.key(back), hex);
            assertEquals(X86Key.regFull(canonical), X86Key.regFull(back), hex);
            if (X86Key.regForm(key)) {
                assertEquals(canonical, back, hex);
            }
        }
        // Fields that can't go together.
        int vexLegacyMap = 0xef | 1 << 11;  // VEX, map 0
        assertNull(X86Key.encode(vexLegacyMap, 0, 0, 0, MRMP));
        int noModRmWithReg = 0x90 | 1 << 22;  // nop has no ModRM
        assertNull(X86Key.encode(noModRmWithReg, 0, 0, 0, MRMP));
    }
}
