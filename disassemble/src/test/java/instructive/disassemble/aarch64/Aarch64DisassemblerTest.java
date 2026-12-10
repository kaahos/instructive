package instructive.disassemble.aarch64;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import instructive.disassemble.Instruction;
import instructive.disassemble.InstructionKind;
import java.util.List;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

class Aarch64DisassemblerTest {
    private final Aarch64Disassembler disassembler = new Aarch64Disassembler();

    @Test
    void classifiesControlFlowAndResolvesTargets() {
        long base = 0x1_0000_1000L;
        assertBranch(0x14000002, base, "b", InstructionKind.BRANCH, base + 8);
        assertBranch(0x97ffffff, base, "bl", InstructionKind.CALL, base - 4);
        assertBranch(0x54000040, base, "b.eq", InstructionKind.CONDITIONAL_BRANCH, base + 8);
        assertBranch(0xb4000780, base, "cbz", InstructionKind.CONDITIONAL_BRANCH, base + 0xf0);
        assertBranch(0x36000088, base, "tbz", InstructionKind.CONDITIONAL_BRANCH, base + 0x10);
        assertKind(0xd61f0100, "br x8", InstructionKind.INDIRECT_BRANCH);
        assertKind(0xd63f0100, "blr x8", InstructionKind.INDIRECT_CALL);
        assertKind(0xd65f03c0, "ret", InstructionKind.RETURN);
        assertTrue(InstructionKind.CONDITIONAL_BRANCH.isControlFlow());
        assertFalse(InstructionKind.LOAD.isControlFlow());
    }

    @Test
    void classifiesDataAndSystemInstructions() {
        assertKind(0xb9400828, "ldr w8, [x1, #0x8]", InstructionKind.LOAD);
        assertKind(0xa9bf7bfd, "stp x29, x30, [sp, #-0x10]!", InstructionKind.STORE);
        assertKind(0x88e8fd4d, "casal w8, w13, [x10]", InstructionKind.ATOMIC);
        assertKind(0xf8e00062, "ldaddal x0, x2, [x3]", InstructionKind.ATOMIC);
        assertKind(0x88dffd4a, "ldar w10, [x10]", InstructionKind.LOAD);
        assertKind(0xf980c1b0, "prfm pstl1keep, [x13, #0x180]", InstructionKind.PREFETCH);
        assertKind(0xf2a28c48, "movk x8, #0x1462, lsl #16", InstructionKind.ALU);
        assertKind(0x1e600864, "fmul d4, d3, d0", InstructionKind.FLOATING_POINT);
        assertKind(0xd5033bbf, "dmb ish", InstructionKind.SYSTEM);
        assertKind(0xd503201f, "nop", InstructionKind.SYSTEM);
        assertKind(0xd4200000, "brk #0", InstructionKind.EXCEPTION);
        assertKind(0x00000000, "udf #0x0", InstructionKind.EXCEPTION);
    }

    @Test
    void decodesCommonShortSequenceCompression() {
        // CSSC (Armv8.9): C2 emits these for Math.max/min on CPUs that have it (qemu's "max").
        assertKind(0x1ac96650, "umax w16, w18, w9", InstructionKind.ALU);
        assertKind(0x91c26037, "smax x23, x1, #-0x68", InstructionKind.ALU);
        assertKind(0x11ce73d4, "umin w20, w30, #0x9c", InstructionKind.ALU);
        assertKind(0xdac01800, "ctz x0, x0", InstructionKind.ALU);
        assertKind(0x5ac01dad, "cnt w13, w13", InstructionKind.ALU);
        assertKind(0x5ac02254, "abs w20, w18", InstructionKind.ALU);
    }

    @Test
    void decodesAdvancedSimd() {
        // C2's vector code and stubs: arithmetic and permutes are SIMD, structures load or store.
        assertKind(0x4ea28420, "add v0.4s, v1.4s, v2.4s", InstructionKind.SIMD);
        assertKind(0x0e205a31, "cnt v17.8b, v17.8b", InstructionKind.SIMD);
        assertKind(0x4eb1b820, "addv s0, v1.4s", InstructionKind.SIMD);
        assertKind(0x4fc21820, "fmla v0.2d, v1.2d, v2.d[1]", InstructionKind.SIMD);
        assertKind(0x0e0c3c20, "mov w0, v1.s[1]", InstructionKind.SIMD);
        assertKind(0x4e040c20, "dup v0.4s, w1", InstructionKind.SIMD);
        assertKind(0x4e284820, "aese v0.16b, v1.16b", InstructionKind.SIMD);
        // printf's "%#016llx", as LLVM prints it: no prefix for zero.
        assertKind(0x6f00e400, "movi v0.2d, #0000000000000000", InstructionKind.SIMD);
        assertKind(0x4cc2a820, "ld1 { v0.4s, v1.4s }, [x1], x2", InstructionKind.LOAD);
        assertKind(0x0d409020, "ld1 { v0.s }[1], [x1]", InstructionKind.LOAD);
        assertKind(0x4d40c820, "ld1r { v0.4s }, [x1]", InstructionKind.LOAD);
        assertKind(0x4c9fafe2, "st1 { v2.2d, v3.2d }, [sp], #32", InstructionKind.STORE);
        // Scalar floating point beside it.
        assertKind(0x1e610400, "fccmp d0, d1, #0x0, eq", InstructionKind.FLOATING_POINT);
        assertKind(0x1e58c020, "fcvtzs w0, d1, #0x10", InstructionKind.FLOATING_POINT);
        assertKind(0x9eae0020, "fmov x0, v1.d[1]", InstructionKind.FLOATING_POINT);
    }

    @Test
    void reportsWhatItCannotDecode() {
        // prfb #0xf, p5, [x26, z10.s, uxtw]: SVE that C2 doesn't emit is classified, not decoded.
        Instruction simd = disassembler.decode(0x842a174f, 0);
        assertEquals(InstructionKind.SIMD, simd.kind());
        assertFalse(simd.isDecoded());
        assertEquals(".word 0x842a174f", simd.text());
        Instruction unallocated = disassembler.decode(0x0d0bf000, 0);
        assertFalse(unallocated.isDecoded());
    }

    @Test
    void decodesSve() {
        // From C2's code on CPUs with SVE (emulated): data processing is SIMD, memory
        // accesses load or store.
        assertKind(0x2518e3e7, "ptrue p7.b", InstructionKind.SIMD);
        assertKind(0x04b10210, "add z16.s, z16.s, z17.s", InstructionKind.SIMD);
        assertKind(0x04d35e51, "mla z17.d, p7/m, z18.d, z19.d", InstructionKind.SIMD);
        assertKind(0x25b31540, "whilelt p0.s, x10, x19", InstructionKind.SIMD);
        assertKind(0x04813e11, "uaddv d17, p7, z16.s", InstructionKind.SIMD);
        assertKind(0x65d83e50, "fadda d16, p7, d16, z18.d", InstructionKind.SIMD);
        assertKind(0x25009e10, "cmpne p0.b, p7/z, z16.b, #0x0", InstructionKind.SIMD);
        assertKind(0x0420e3e8, "cntb x8", InstructionKind.SIMD);
        assertKind(0x05b2c672, "mov z18.s, p1/m, z19.s", InstructionKind.SIMD);
        assertKind(0x05c13ab7, "mov z23.s, #0xfe007fff", InstructionKind.SIMD);
        // DUP could encode -29, so DUPM isn't shown as MOV.
        assertKind(0x05c1db80, "dupm z0.s, #0xffffffe3", InstructionKind.SIMD);
        assertKind(0xa541a150, "ld1w { z16.s }, p0/z, [x10, #0x1, mul vl]", InstructionKind.LOAD);
        assertKind(0x85355c33, "ld1w { z19.s }, p7/z, [x1, z21.s, uxtw #2]", InstructionKind.LOAD);
        assertKind(0xe541fd70, "st1w { z16.s }, p7, [x11, #0x1, mul vl]", InstructionKind.STORE);
        assertKind(0xe5835bf0, "str z16, [sp, #0x1e, mul vl]", InstructionKind.STORE);
        assertKind(0x858007e0, "ldr p0, [sp, #0x1, mul vl]", InstructionKind.LOAD);
    }

    @Test
    void resolvesPageAddresses() {
        // adrp x0, 0x4000 from 0x1b8: the page base plus four pages.
        Instruction adrp = disassembler.decode(0x90000020, 0x1b8);
        assertEquals("adrp x0, 0x4000", adrp.text());
        assertEquals(OptionalLong.empty(), adrp.branchTarget());
    }

    @Test
    void decodesCodeInOrder() {
        byte[] code = {
            (byte) 0x1f, 0x20, 0x03, (byte) 0xd5, // nop
            0x28, 0x08, 0x40, (byte) 0xb9, // ldr w8, [x1, #0x8]
            0x40, 0x00, 0x00, 0x54, // b.eq +8
            (byte) 0xc0, 0x03, 0x5f, (byte) 0xd6, // ret
            0x01, 0x02 // truncated
        };
        List<Instruction> instructions = disassembler.decodeAll(code, 0x1000);
        assertEquals(List.of("nop", "ldr w8, [x1, #0x8]", "b.eq 0x1010", "ret", ".byte"),
                instructions.stream().map(Instruction::text).toList());
        assertEquals(List.of(0x1000L, 0x1004L, 0x1008L, 0x100cL, 0x1010L),
                instructions.stream().map(Instruction::address).toList());
        assertEquals(2, instructions.get(instructions.size() - 1).length());
        assertEquals(InstructionKind.UNKNOWN, instructions.get(instructions.size() - 1).kind());
    }

    @Test
    void decodesBitMaskImmediates() {
        assertEquals(0xFFL, Aarch64Disassembler.decodeBitMask(0, 7, 0, 32));
        assertEquals(0x5555_5555_5555_5555L, Aarch64Disassembler.decodeBitMask(0, 0x3c, 0, 64));
        assertEquals(0xFFFF_FFFF_FFFF_FFE0L, Aarch64Disassembler.decodeBitMask(1, 58, 59, 64));
        // All ones is reserved.
        assertEquals(0, Aarch64Disassembler.decodeBitMask(1, 63, 0, 64));
    }

    private void assertBranch(int word, long address, String mnemonic, InstructionKind kind, long target) {
        Instruction instruction = disassembler.decode(word, address);
        assertEquals(mnemonic, instruction.mnemonic(), instruction::toString);
        assertEquals(kind, instruction.kind(), instruction::toString);
        assertEquals(OptionalLong.of(target), instruction.branchTarget(), instruction::toString);
        assertTrue(instruction.operands().endsWith("0x" + Long.toHexString(target)), instruction::toString);
    }

    private void assertKind(int word, String text, InstructionKind kind) {
        Instruction instruction = disassembler.decode(word, 0);
        assertEquals(text, instruction.text());
        assertEquals(kind, instruction.kind(), text);
        assertTrue(instruction.isDecoded(), text);
        assertEquals(OptionalLong.empty(), instruction.branchTarget(), text);
    }
}
