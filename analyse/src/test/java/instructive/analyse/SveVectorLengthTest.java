package instructive.analyse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import instructive.analyse.aarch64.SveVectorLength;
import instructive.disassemble.Instruction;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class SveVectorLengthTest {
    // Words as llvm-objdump prints them, little-endian in memory.
    private static List<Instruction> words(String... words) {
        return Listing.decode(Arrays.stream(words).map(word -> word.substring(6, 8) + " " + word.substring(4, 6) + " "
                + word.substring(2, 4) + " " + word.substring(0, 2)).toArray(String[]::new));
    }

    private static Optional<SveVectorLength.Inference> infer(List<Instruction> code) {
        return SveVectorLength.infer(ControlFlowGraph.of(code), Architecture.AARCH64.registers);
    }

    // C2's vectorised kernels, compiled for 256-bit SVE under qemu (MaxVectorSize 32):
    // unrolled main loops step by a vector from one base, post-loops by one vector's elements.
    @ParameterizedTest
    @ValueSource(strings = {"add", "daxpy", "intersect", "select"})
    void infersTheLengthC2CompiledFor(String kernel) {
        Listing listing = Listing.load("sve/" + kernel + "-usesve2.tsv");
        assertTrue(SveVectorLength.usesSve(listing.code()));
        SveVectorLength.Inference inference = infer(listing.code()).orElseThrow();
        assertEquals(32, inference.bytes(), inference.toString());
        assertEquals(SveVectorLength.Method.STRIDE, inference.method());
        assertEquals(0, inference.others(), inference.toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"add", "daxpy", "intersect", "select"})
    void neonCodeHasNoSve(String kernel) {
        assertFalse(SveVectorLength.usesSve(Listing.load("sve/" + kernel + "-usesve0.tsv").code()));
    }

    // int c[i] = a[i] + b[i], unrolled twice at 128 bits: each array at +0x10 and +0x20 from
    // the base the index gives, so 16 bytes a vector.
    @Test
    void unrolledCopiesAreAVectorApart() {
        List<Instruction> code = words("937e7d6a", "8b0a002c", "8b0a004d", "8b0a006e", "9100418f", "a540bdf0",
                "910041af", "a540bdf1", "04b10210", "910041cf", "e540fdf0", "9100818f", "a540bdf0", "910081af",
                "a540bdf1", "04b10210", "910081cf", "e540fdf0", "1100216b", "6b04017f", "54fffd8b", "d65f03c0");
        assertEquals(new SveVectorLength.Inference(16, SveVectorLength.Method.STRIDE, 3, 0), infer(code).orElseThrow());
    }

    // The same, not unrolled, at 512 bits: one access per array, the index (scaled by 4,
    // sbfiz x10, x11, #2, #32) stepping 16 ints, 64 bytes.
    @Test
    void aLoopNotUnrolledCoversItsStep() {
        List<Instruction> code = words("937e7d6a", "8b0a002c", "a540bd90", "8b0a004d", "a540bdb1", "04b10210",
                "8b0a006e", "e540fdd0", "1100416b", "6b04017f", "54fffecb", "d65f03c0");
        assertEquals(new SveVectorLength.Inference(64, SveVectorLength.Method.STEP, 1, 0), infer(code).orElseThrow());
    }

    // ld1d { z16.d }, p7/z, [x1, x11, lsl #3] with x11 stepping 4: 4 doubles, 256 bits.
    @Test
    void aRegisterIndexIsScaledByItsShift() {
        List<Instruction> code = words("a5eb5c30", "a5eb5c51", "65d10210", "e5eb5c70", "9100116b", "eb04017f",
                "54ffff4b", "d65f03c0");
        assertEquals(new SveVectorLength.Inference(32, SveVectorLength.Method.STEP, 1, 0), infer(code).orElseThrow());
    }

    // Bytes widened to ints (ld1b { z16.s }) 16 bytes apart fill a 64-byte vector; the ints
    // stored are 0x40 apart, through the pointer's own update.
    @Test
    void anExtendingLoadCoversAFractionOfAVector() {
        List<Instruction> code = words("9100418f", "a440bdf0", "e540fdb0", "9100818f", "a440bdf1", "910101ad",
                "e540fdb1", "9100818c", "eb04019f", "54fffeeb", "d65f03c0");
        assertEquals(new SveVectorLength.Inference(64, SveVectorLength.Method.STRIDE, 2, 0), infer(code).orElseThrow());
    }

    // Scalar code: no SVE and nothing inferred.
    @Test
    void scalarCodeShowsNothing() {
        List<Instruction> code = Listing.load("hash-code.tsv").code();
        assertFalse(SveVectorLength.usesSve(code));
        assertTrue(infer(code).isEmpty());
    }

    // The chart's bars: z registers are as many 64-bit elements high as the length holds.
    @Test
    void barsAreTheLengthsElements() {
        Instruction add = words("04b10210").get(0); // add z16.s, z16.s, z17.s
        assertEquals(2, IssueSchedule.lanes(add));
        assertEquals(4, IssueSchedule.lanes(add, 32));
        assertEquals(8, IssueSchedule.lanes(add, 64));
        assertEquals(2, IssueSchedule.lanes(Listing.decode("20 84 a2 4e").get(0), 64)); // NEON add v0.4s
    }
}
