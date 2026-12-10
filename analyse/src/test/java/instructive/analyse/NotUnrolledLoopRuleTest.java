package instructive.analyse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import instructive.disassemble.Instruction;
import instructive.disassemble.InstructionKind;
import instructive.disassemble.aarch64.Aarch64RegisterModel;
import java.util.List;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class NotUnrolledLoopRuleTest {
    private static final long BASE = Listing.BASE;

    // A loop with a 64-bit counter, used as a scaled index: one element per iteration.
    private static final String[] WIDE_INDEX = {
        "03 78 62 b8", // ldr w3, [x0, x2, lsl #2]
        "84 00 03 0b", // add w4, w4, w3
        "42 04 00 91", // add x2, x2, #0x1
        "5f 00 01 eb", // cmp x2, x1
        "8b ff ff 54", // b.lt (to the loop start)
        "c0 03 5f d6", // ret
    };

    // A pointer stepped by the size of the 8-byte element it loads.
    private static final String[] POINTER = {
        "03 00 40 f9", // ldr x3, [x0]
        "84 00 03 8b", // add x4, x4, x3
        "00 20 00 91", // add x0, x0, #0x8
        "1f 00 01 eb", // cmp x0, x1
        "83 ff ff 54", // b.lo (to the loop start)
        "c0 03 5f d6", // ret
    };

    // A pointer stepped past the pair of 8-byte elements it loads: unrolled by 2.
    private static final String[] POINTER_PAIR = {
        "03 14 40 a9", // ldp x3, x5, [x0]
        "84 00 03 8b", // add x4, x4, x3
        "84 00 05 8b", // add x4, x4, x5
        "00 40 00 91", // add x0, x0, #0x10
        "1f 00 01 eb", // cmp x0, x1
        "63 ff ff 54", // b.lo (to the loop start)
        "c0 03 5f d6", // ret
    };

    private final Aarch64RegisterModel registers = new Aarch64RegisterModel();

    @Test
    void findsTheLoopWhoseConditionCallsAMethod() {
        Listing method = Listing.load("sum-with-call-in-condition.tsv");
        List<NotUnrolledLoop> loops = new NotUnrolledLoopRule(Architecture.AARCH64.induction).apply(method.code(), registers, method::count);
        assertEquals(1, loops.size(), () -> describe(loops));
        NotUnrolledLoop loop = loops.get(0);
        // Entered by a branch to +0x068, the loop's header; the padding before it isn't
        // part of the loop.
        assertEquals(BASE + 0x68, loop.header());
        assertEquals(18, loop.length(), () -> describe(loops));
        assertTrue(loop.instructions().stream().noneMatch(i -> i.mnemonic().equals("nop") && i.address() < loop.header()));
        // i, in w13: i + 1 is computed into w29, which survives the call, and moved back.
        assertEquals("x13", loop.inductionVariable());
        assertEquals(1, loop.step());
        assertEquals(List.of("add w29, w13, #0x1", "mov w13, w29"),
                loop.stepInstructions().stream().map(Instruction::text).toList());
        assertFalse(loop.wide());
        // The call to limit(), each iteration.
        assertEquals(1, loop.calls().size());
        assertEquals(BASE + 0x8c, loop.calls().get(0).address());
        // All the method's samples.
        assertEquals(method.total(), loop.samples());
    }

    @Test
    void leavesUnrolledLoopsAndTheirColdTailsAlone() {
        // Unrolled 16 times (and vectorised); its post-loop steps by one, but is cold.
        Listing method = Listing.load("sum.tsv");
        assertTrue(new NotUnrolledLoopRule(Architecture.AARCH64.induction).apply(method.code(), registers, method::count).isEmpty());
        // Without samples, the post-loop is reported.
        List<NotUnrolledLoop> unsampled = new NotUnrolledLoopRule(Architecture.AARCH64.induction).apply(method.code(), registers);
        assertEquals(1, unsampled.size(), () -> describe(unsampled));
        assertEquals(BASE + 0x124, unsampled.get(0).header());
        assertEquals(List.of("add w16, w16, #0x1"),
                unsampled.get(0).stepInstructions().stream().map(Instruction::text).toList());
    }

    @Test
    void findsAnIndexScaledByAnInstructionOfItsOwn() {
        // c[i] = a[i] + b[i] with limit(a) in the condition: i, in w29, is stepped by one
        // and scaled by sbfiz x10, x29, #2, #32 before it is added to each array.
        Listing method = Listing.load("add-with-call-in-condition.tsv");
        List<NotUnrolledLoop> loops = new NotUnrolledLoopRule(Architecture.AARCH64.induction).apply(method.code(), registers, method::count);
        assertEquals(1, loops.size(), () -> describe(loops));
        NotUnrolledLoop loop = loops.get(0);
        assertEquals(BASE + 0x80, loop.header());
        assertEquals("x29", loop.inductionVariable());
        assertEquals(1, loop.step());
        assertEquals(List.of("add w29, w29, #0x1"), loop.stepInstructions().stream().map(Instruction::text).toList());
        assertEquals(1, loop.calls().size());
        assertTrue(loop.instructions().stream().noneMatch(i -> i.kind() == InstructionKind.SIMD));
    }

    @Test
    void leavesAVectorisedLoopAlone() {
        // The same loop with a.length in the condition: 8 copies of 4-lane vector adds,
        // 32 elements per iteration, scaled by sbfiz just the same.
        Listing method = Listing.load("add.tsv");
        assertTrue(new NotUnrolledLoopRule(Architecture.AARCH64.induction).apply(method.code(), registers, method::count).isEmpty());
        assertTrue(method.code().stream().filter(i -> i.kind() == InstructionKind.SIMD).count() >= 8);
    }

    @Test
    void leavesALoopVectorisedWithSveAlone() {
        // The same loop on a CPU with SVE (from a CI runner): 4 copies of an SVE add per
        // iteration, each with two ld1w and an st1w, after a ptrue in the prologue.
        Listing method = Listing.load("add-sve.tsv");
        assertTrue(method.code().stream().filter(Architecture.AARCH64.vectorisation::isVector).count() >= 16);
        assertFalse(ControlFlowGraph.of(method.code()).loops().isEmpty());
        assertTrue(new NotUnrolledLoopRule(Architecture.AARCH64.induction).apply(method.code(), registers, method::count).isEmpty());
        // Without the samples, the pre-loop and post-loop, one element per iteration, are found.
        assertEquals(2, new NotUnrolledLoopRule(Architecture.AARCH64.induction).apply(method.code(), registers).size());
    }

    @Test
    void leavesUnrolledRecurrencesAlone() {
        assertTrue(new NotUnrolledLoopRule(Architecture.AARCH64.induction).apply(Listing.decode(LongDependencyChainRuleTest.HASH_LOOP), registers).isEmpty());
        assertTrue(new NotUnrolledLoopRule(Architecture.AARCH64.induction).apply(Listing.decode(LongDependencyChainRuleTest.DELTA_LOOP), registers).isEmpty());
    }

    @Test
    void flagsAWideCounter() {
        List<NotUnrolledLoop> loops = new NotUnrolledLoopRule(Architecture.AARCH64.induction).apply(Listing.decode(WIDE_INDEX), registers);
        assertEquals(1, loops.size());
        assertEquals("x2", loops.get(0).inductionVariable());
        assertEquals(1, loops.get(0).step());
        assertTrue(loops.get(0).wide());
        assertTrue(loops.get(0).calls().isEmpty());
    }

    @Test
    void countsAPointersStepInElements() {
        List<NotUnrolledLoop> loops = new NotUnrolledLoopRule(Architecture.AARCH64.induction).apply(Listing.decode(POINTER), registers);
        assertEquals(1, loops.size());
        assertEquals("x0", loops.get(0).inductionVariable());
        assertEquals(8, loops.get(0).step());
        assertTrue(new NotUnrolledLoopRule(Architecture.AARCH64.induction).apply(Listing.decode(POINTER_PAIR), registers).isEmpty());
    }

    @Test
    void elementSizes() {
        assertEquals(4, elementSize(Listing.decode("6e 2d 40 b9").get(0))); // ldr w14, [x11, #0x2c]
        assertEquals(8, elementSize(Listing.decode("03 14 40 a9").get(0))); // ldp x3, x5, [x0]
        assertEquals(8, elementSize(Listing.decode("e2 07 00 f9").get(0))); // str x2, [sp, #0x8]
        assertEquals(1, elementSize(Listing.decode("20 00 40 39").get(0))); // ldrb w0, [x1]
        assertEquals(2, elementSize(Listing.decode("20 00 40 79").get(0))); // ldrh w0, [x1]
        assertEquals(4, elementSize(Listing.decode("20 00 80 b9").get(0))); // ldrsw x0, [x1]
    }

    @Test
    void findsTheLoopWhoseConditionCallsAMethodOnX86() {
        Listing method = Architecture.X86.load("sum-with-call-in-condition.tsv");
        List<NotUnrolledLoop> loops = x86().apply(method.code(), Architecture.X86.registers, method::count);
        assertEquals(1, loops.size(), () -> describe(loops));
        NotUnrolledLoop loop = loops.get(0);
        assertEquals(BASE + 0x50, loop.header());
        // i, in ebp, which survives the call: inc ebp, used as add eax, dword ptr [rsi + 4*rbp + 0x10]...
        assertEquals("rbp", loop.inductionVariable());
        assertEquals(1, loop.step());
        assertEquals(List.of("inc ebp"), loop.stepInstructions().stream().map(Instruction::text).toList());
        assertFalse(loop.wide());
        assertEquals(1, loop.calls().size());
        assertEquals(method.total(), loop.samples());
    }

    @Test
    void findsTheLoopThatCouldNotBeVectorisedOnX86() {
        Listing method = Architecture.X86.load("add-with-call-in-condition.tsv");
        List<NotUnrolledLoop> loops = x86().apply(method.code(), Architecture.X86.registers, method::count);
        assertEquals(1, loops.size(), () -> describe(loops));
        assertEquals(BASE + 0x7b, loops.get(0).header());
        assertEquals(1, loops.get(0).step());
        assertEquals(1, loops.get(0).calls().size());
        assertTrue(loops.get(0).instructions().stream().noneMatch(i -> i.kind() == InstructionKind.SIMD));
    }

    @Test
    void leavesUnrolledLoopsAloneOnX86() {
        // sum: unrolled 16 times (add ecx, 0x10); add: vectorised with paddd; sumByLong:
        // an int-counted inner loop, unrolled 4 times.
        for (String listing : List.of("sum.tsv", "add.tsv", "sum-by-long.tsv")) {
            Listing method = Architecture.X86.load(listing);
            assertTrue(x86().apply(method.code(), Architecture.X86.registers, method::count).isEmpty(), listing);
        }
        // Without samples, sum's post-loop is reported.
        List<NotUnrolledLoop> unsampled = x86().apply(Architecture.X86.load("sum.tsv").code(), Architecture.X86.registers);
        assertEquals(1, unsampled.size(), () -> describe(unsampled));
        assertEquals(BASE + 0xe0, unsampled.get(0).header());
        assertEquals(List.of("inc ecx"), unsampled.get(0).stepInstructions().stream().map(Instruction::text).toList());
    }

    @Test
    void x86Steps() {
        InductionModel model = Architecture.X86.induction;
        // add r8d, 0x4; sub rcx, 0x10; dec r9d; lea r10, [r10 + 0x8]
        assertEquals(new InductionModel.Step(4, false), model.step(x86("41 83 c0 04")).orElseThrow());
        assertEquals(new InductionModel.Step(-16, true), model.step(x86("48 83 e9 10")).orElseThrow());
        assertEquals(new InductionModel.Step(-1, false), model.step(x86("41 ff c9")).orElseThrow());
        assertEquals(new InductionModel.Step(8, true), model.step(x86("4d 8d 52 08")).orElseThrow());
        // add eax, dword ptr [rsi + 4*rcx + 0x10]: neither a step nor a move, but an index and an access
        Instruction load = x86("03 44 8e 10");
        assertTrue(model.step(load).isEmpty());
        assertFalse(model.isMove(load));
        assertEquals(java.util.Set.of("rcx"), model.indexes(load));
        assertEquals(new InductionModel.Access("rsi", 4), model.access(load).orElseThrow());
        // movsxd r10, ecx: an index extended on its own
        assertEquals(java.util.Set.of("rcx"), model.indexes(x86("4c 63 d1")));
    }

    @Test
    void countsAPointersStepInElementsOnX86() {
        // mov rbx, qword ptr [rdi]; add rax, rbx; add rdi, 0x8; cmp rdi, rsi; jb (to the loop start); ret
        List<Instruction> code = Listing.decode(Architecture.X86.disassembler,
                "48 8b 1f", "48 03 c3", "48 83 c7 08", "48 3b fe", "72 f1", "c3");
        List<NotUnrolledLoop> loops = x86().apply(code, Architecture.X86.registers);
        assertEquals(1, loops.size(), () -> describe(loops));
        assertEquals("rdi", loops.get(0).inductionVariable());
        assertEquals(8, loops.get(0).step());
        assertTrue(loops.get(0).wide());
    }

    private static NotUnrolledLoopRule x86() {
        return new NotUnrolledLoopRule(Architecture.X86.induction);
    }

    private static Instruction x86(String bytes) {
        return Listing.decode(Architecture.X86.disassembler, bytes).get(0);
    }

    private static int elementSize(Instruction instruction) {
        return Architecture.AARCH64.induction.access(instruction).orElseThrow().elementSize();
    }

    private static String describe(List<NotUnrolledLoop> loops) {
        return loops.stream()
                .map(loop -> String.format("+0x%x, %d instructions, %s by %d: %s", loop.header() - BASE, loop.length(),
                        loop.inductionVariable(), loop.step(),
                        loop.instructions().stream().map(Instruction::text).collect(Collectors.joining("; "))))
                .collect(Collectors.joining("\n"));
    }
}
