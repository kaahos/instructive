package instructive.analyse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import instructive.disassemble.Instruction;
import java.util.List;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class MissedReductionVectorisationRuleTest {
    // sum += a[i], unrolled 4 times: one accumulator, w0, four adjacent ints.
    private static final String[] AARCH64_SUM = {
        "25 10 40 b9", // ldr w5, [x1, #0x10]
        "00 00 05 0b", // add w0, w0, w5
        "26 14 40 b9", // ldr w6, [x1, #0x14]
        "00 00 06 0b", // add w0, w0, w6
        "27 18 40 b9", // ldr w7, [x1, #0x18]
        "00 00 07 0b", // add w0, w0, w7
        "28 1c 40 b9", // ldr w8, [x1, #0x1c]
        "00 00 08 0b", // add w0, w0, w8
        "21 40 00 91", // add x1, x1, #0x10
        "63 10 00 11", // add w3, w3, #0x4
        "7f 00 04 6b", // cmp w3, w4
        "ab fe ff 54", // b.lt (to the loop start)
        "c0 03 5f d6", // ret
    };

    // The same over floats: reordering would round differently.
    private static final String[] AARCH64_FLOAT_SUM = {
        "25 10 40 bd", // ldr s5, [x1, #0x10]
        "00 28 25 1e", // fadd s0, s0, s5
        "26 14 40 bd", // ldr s6, [x1, #0x14]
        "00 28 26 1e", // fadd s0, s0, s6
        "27 18 40 bd", // ldr s7, [x1, #0x18]
        "00 28 27 1e", // fadd s0, s0, s7
        "30 1c 40 bd", // ldr s16, [x1, #0x1c]
        "00 28 30 1e", // fadd s0, s0, s16
        "21 40 00 91", // add x1, x1, #0x10
        "63 10 00 11", // add w3, w3, #0x4
        "7f 00 04 6b", // cmp w3, w4
        "ab fe ff 54", // b.lt (to the loop start)
        "c0 03 5f d6", // ret
    };

    // The second pair of elements is two further on.
    private static final String[] AARCH64_NOT_ADJACENT = {
        "25 10 40 b9", // ldr w5, [x1, #0x10]
        "00 00 05 0b", // add w0, w0, w5
        "26 14 40 b9", // ldr w6, [x1, #0x14]
        "00 00 06 0b", // add w0, w0, w6
        "27 20 40 b9", // ldr w7, [x1, #0x20]
        "00 00 07 0b", // add w0, w0, w7
        "28 24 40 b9", // ldr w8, [x1, #0x24]
        "00 00 08 0b", // add w0, w0, w8
        "21 40 00 91", // add x1, x1, #0x10
        "63 10 00 11", // add w3, w3, #0x4
        "7f 00 04 6b", // cmp w3, w4
        "ab fe ff 54", // b.lt (to the loop start)
        "c0 03 5f d6", // ret
    };

    // One element is shifted before it is added, the others aren't.
    private static final String[] AARCH64_DIFFERENT_SHAPES = {
        "25 10 40 b9", // ldr w5, [x1, #0x10]
        "00 00 05 0b", // add w0, w0, w5
        "26 14 40 b9", // ldr w6, [x1, #0x14]
        "c6 78 1f 53", // lsl w6, w6, #1
        "00 00 06 0b", // add w0, w0, w6
        "21 20 00 91", // add x1, x1, #0x8
        "63 08 00 11", // add w3, w3, #0x2
        "7f 00 04 6b", // cmp w3, w4
        "0b ff ff 54", // b.lt (to the loop start)
        "c0 03 5f d6", // ret
    };

    // A prefix sum: each partial sum is stored, so it's a scan, not a reduction.
    private static final String[] AARCH64_PREFIX_SUM = {
        "25 10 40 b9", // ldr w5, [x1, #0x10]
        "00 00 05 0b", // add w0, w0, w5
        "40 10 00 b9", // str w0, [x2, #0x10]
        "26 14 40 b9", // ldr w6, [x1, #0x14]
        "00 00 06 0b", // add w0, w0, w6
        "40 14 00 b9", // str w0, [x2, #0x14]
        "21 20 00 91", // add x1, x1, #0x8
        "42 20 00 91", // add x2, x2, #0x8
        "63 08 00 11", // add w3, w3, #0x2
        "7f 00 04 6b", // cmp w3, w4
        "cb fe ff 54", // b.lt (to the loop start)
        "c0 03 5f d6", // ret
    };

    // h ^= a[i] << 3, unrolled twice: an exclusive or of shifted elements.
    private static final String[] AARCH64_XOR_SHIFTED = {
        "25 10 40 b9", // ldr w5, [x1, #0x10]
        "a5 70 1d 53", // lsl w5, w5, #3
        "00 00 05 4a", // eor w0, w0, w5
        "26 14 40 b9", // ldr w6, [x1, #0x14]
        "c6 70 1d 53", // lsl w6, w6, #3
        "00 00 06 4a", // eor w0, w0, w6
        "21 20 00 91", // add x1, x1, #0x8
        "63 08 00 11", // add w3, w3, #0x2
        "7f 00 04 6b", // cmp w3, w4
        "eb fe ff 54", // b.lt (to the loop start)
        "c0 03 5f d6", // ret
    };

    // A product of longs: Advanced SIMD has no 64-bit multiply.
    private static final String[] AARCH64_LONG_PRODUCT = {
        "25 08 40 f9", // ldr x5, [x1, #0x10]
        "00 7c 05 9b", // mul x0, x0, x5
        "26 0c 40 f9", // ldr x6, [x1, #0x18]
        "00 7c 06 9b", // mul x0, x0, x6
        "21 40 00 91", // add x1, x1, #0x10
        "63 08 00 11", // add w3, w3, #0x2
        "7f 00 04 6b", // cmp w3, w4
        "2b ff ff 54", // b.lt (to the loop start)
        "c0 03 5f d6", // ret
    };

    // An add then an exclusive or: not one operation.
    private static final String[] AARCH64_MIXED = {
        "25 10 40 b9", // ldr w5, [x1, #0x10]
        "00 00 05 0b", // add w0, w0, w5
        "26 14 40 b9", // ldr w6, [x1, #0x14]
        "00 00 06 4a", // eor w0, w0, w6
        "21 20 00 91", // add x1, x1, #0x8
        "63 08 00 11", // add w3, w3, #0x2
        "7f 00 04 6b", // cmp w3, w4
        "2b ff ff 54", // b.lt (to the loop start)
        "c0 03 5f d6", // ret
    };

    // The sum with a vector instruction in the loop: already vectorised.
    private static final String[] AARCH64_VECTORISED = {
        "25 10 40 b9", // ldr w5, [x1, #0x10]
        "00 00 05 0b", // add w0, w0, w5
        "26 14 40 b9", // ldr w6, [x1, #0x14]
        "00 00 06 0b", // add w0, w0, w6
        "21 84 a2 4e", // add.4s v1, v1, v2
        "21 20 00 91", // add x1, x1, #0x8
        "63 08 00 11", // add w3, w3, #0x2
        "7f 00 04 6b", // cmp w3, w4
        "0b ff ff 54", // b.lt (to the loop start)
        "c0 03 5f d6", // ret
    };

    // Two elements loaded by one ldp, as C2 loads the first two of an unrolled sum.
    private static final String[] AARCH64_LOAD_PAIR = {
        "25 18 42 29", // ldp w5, w6, [x1, #0x10]
        "00 00 05 0b", // add w0, w0, w5
        "00 00 06 0b", // add w0, w0, w6
        "21 20 00 91", // add x1, x1, #0x8
        "63 08 00 11", // add w3, w3, #0x2
        "7f 00 04 6b", // cmp w3, w4
        "4b ff ff 54", // b.lt (to the loop start)
        "c0 03 5f d6", // ret
    };

    // The first element spilled to the stack and reloaded before it is added.
    private static final String[] AARCH64_SPILLED = {
        "25 10 40 b9", // ldr w5, [x1, #0x10]
        "e5 0b 00 b9", // str w5, [sp, #0x8]
        "26 14 40 b9", // ldr w6, [x1, #0x14]
        "e7 0b 40 b9", // ldr w7, [sp, #0x8]
        "00 00 07 0b", // add w0, w0, w7
        "00 00 06 0b", // add w0, w0, w6
        "21 20 00 91", // add x1, x1, #0x8
        "63 08 00 11", // add w3, w3, #0x2
        "7f 00 04 6b", // cmp w3, w4
        "eb fe ff 54", // b.lt (to the loop start)
        "c0 03 5f d6", // ret
    };

    // sum += a[i], unrolled 4 times, each load folded into its add.
    private static final String[] X86_FOLDED_SUM = {
        "03 44 8e 10", // add eax, dword ptr [rsi + 4*rcx + 0x10]
        "03 44 8e 14", // add eax, dword ptr [rsi + 4*rcx + 0x14]
        "03 44 8e 18", // add eax, dword ptr [rsi + 4*rcx + 0x18]
        "03 44 8e 1c", // add eax, dword ptr [rsi + 4*rcx + 0x1c]
        "83 c1 04", // add ecx, 0x4
        "39 d1", // cmp ecx, edx
        "7c e9", // jl (to the loop start)
        "c3", // ret
    };

    // The same over doubles.
    private static final String[] X86_DOUBLE_SUM = {
        "f2 0f 58 44 ce 10", // addsd xmm0, qword ptr [rsi + 8*rcx + 0x10]
        "f2 0f 58 44 ce 18", // addsd xmm0, qword ptr [rsi + 8*rcx + 0x18]
        "83 c1 02", // add ecx, 0x2
        "39 d1", // cmp ecx, edx
        "7c ed", // jl (to the loop start)
        "c3", // ret
    };

    // Bytes summed, one spilled to the stack and added from there, as C2 does when out of registers.
    private static final String[] X86_SPILLED = {
        "44 0f b6 44 0e 10", // movzx r8d, byte ptr [rsi + rcx + 0x10]
        "44 89 44 24 08", // mov dword ptr [rsp + 0x8], r8d
        "44 0f b6 4c 0e 11", // movzx r9d, byte ptr [rsi + rcx + 0x11]
        "44 01 c8", // add eax, r9d
        "03 44 24 08", // add eax, dword ptr [rsp + 0x8]
        "83 c1 02", // add ecx, 0x2
        "39 d1", // cmp ecx, edx
        "7c e1", // jl (to the loop start)
        "c3", // ret
    };

    // A product of longs: a 64-bit vector multiply needs AVX-512DQ.
    private static final String[] X86_LONG_PRODUCT = {
        "48 0f af 44 ce 10", // imul rax, qword ptr [rsi + 8*rcx + 0x10]
        "48 0f af 44 ce 18", // imul rax, qword ptr [rsi + 8*rcx + 0x18]
        "83 c1 02", // add ecx, 0x2
        "39 d1", // cmp ecx, edx
        "7c ed", // jl (to the loop start)
        "c3", // ret
    };


    private static List<MissedReductionVectorisation> apply(Architecture architecture, String... code) {
        List<Instruction> instructions = Listing.decode(architecture.disassembler, code);
        return new MissedReductionVectorisationRule(architecture.vectorisation).apply(instructions, architecture.registers);
    }

    private static List<MissedReductionVectorisation> apply(Architecture architecture, Listing listing) {
        return new MissedReductionVectorisationRule(architecture.vectorisation)
                .apply(listing.code(), architecture.registers, listing::count);
    }

    private static String describe(List<MissedReductionVectorisation> findings) {
        return findings.stream().map(finding -> finding.operation() + " x" + finding.lanes() + ": "
                + finding.reductions() + " " + finding.elements()).collect(Collectors.joining("\n"));
    }

    @Test
    void findsAnUnrolledSum() {
        List<MissedReductionVectorisation> findings = apply(Architecture.AARCH64, AARCH64_SUM);
        assertEquals(1, findings.size(), describe(findings));
        MissedReductionVectorisation sum = findings.get(0);
        assertEquals("add w", sum.operation());
        assertEquals("x0", sum.carriedRegister());
        assertEquals(4, sum.lanes());
        assertEquals(4, sum.elementSize());
        assertEquals(List.of(), sum.elementOperations());
        // Each element is its load, in the order of the elements in memory.
        for (int lane = 0; lane < 4; lane++) {
            List<Instruction> element = sum.elements().get(lane);
            assertEquals(1, element.size(), describe(findings));
            assertEquals("ldr", element.get(0).mnemonic());
            assertTrue(element.get(0).operands().endsWith("#0x" + Integer.toHexString(0x10 + 4 * lane) + "]"),
                    describe(findings));
        }
    }

    @Test
    void ignoresAFloatingPointSum() {
        assertEquals(List.of(), apply(Architecture.AARCH64, AARCH64_FLOAT_SUM));
        assertEquals(List.of(), apply(Architecture.X86, X86_DOUBLE_SUM));
    }

    @Test
    void needsAdjacentElements() {
        assertEquals(List.of(), apply(Architecture.AARCH64, AARCH64_NOT_ADJACENT));
    }

    @Test
    void needsElementsOfOneShape() {
        assertEquals(List.of(), apply(Architecture.AARCH64, AARCH64_DIFFERENT_SHAPES));
    }

    @Test
    void ignoresAPrefixSum() {
        assertEquals(List.of(), apply(Architecture.AARCH64, AARCH64_PREFIX_SUM));
    }

    @Test
    void needsOneOperation() {
        assertEquals(List.of(), apply(Architecture.AARCH64, AARCH64_MIXED));
    }

    @Test
    void ignoresAVectorisedLoop() {
        assertEquals(List.of(), apply(Architecture.AARCH64, AARCH64_VECTORISED));
    }

    @Test
    void ignoresProductsWithoutAVectorMultiply() {
        assertEquals(List.of(), apply(Architecture.AARCH64, AARCH64_LONG_PRODUCT));
        assertEquals(List.of(), apply(Architecture.X86, X86_LONG_PRODUCT));
    }

    @Test
    void findsAnExclusiveOrOfComputedElements() {
        List<MissedReductionVectorisation> findings = apply(Architecture.AARCH64, AARCH64_XOR_SHIFTED);
        assertEquals(1, findings.size(), describe(findings));
        assertEquals("eor w", findings.get(0).operation());
        assertEquals(2, findings.get(0).lanes());
        assertEquals(List.of("lsl"), findings.get(0).elementOperations().stream().map(Instruction::mnemonic).toList());
    }

    @Test
    void readsBothElementsOfALoadPair() {
        List<MissedReductionVectorisation> findings = apply(Architecture.AARCH64, AARCH64_LOAD_PAIR);
        assertEquals(1, findings.size(), describe(findings));
        assertEquals(2, findings.get(0).lanes());
        assertEquals(4, findings.get(0).elementSize());
    }

    @Test
    void followsSpills() {
        List<MissedReductionVectorisation> aarch64 = apply(Architecture.AARCH64, AARCH64_SPILLED);
        assertEquals(1, aarch64.size(), describe(aarch64));
        // The first element: its load, the spill and the reload.
        assertEquals(List.of("ldr", "str", "ldr"),
                aarch64.get(0).elements().get(0).stream().map(Instruction::mnemonic).toList(), describe(aarch64));
        List<MissedReductionVectorisation> x86 = apply(Architecture.X86, X86_SPILLED);
        assertEquals(1, x86.size(), describe(x86));
        assertEquals("add d", x86.get(0).operation());
        assertEquals(1, x86.get(0).elementSize());
        assertEquals(List.of("movzx", "mov"),
                x86.get(0).elements().get(0).stream().map(Instruction::mnemonic).toList(), describe(x86));
    }

    @Test
    void findsLoadsFoldedIntoTheAdds() {
        List<MissedReductionVectorisation> findings = apply(Architecture.X86, X86_FOLDED_SUM);
        assertEquals(1, findings.size(), describe(findings));
        assertEquals("add d", findings.get(0).operation());
        assertEquals("rax", findings.get(0).carriedRegister());
        assertEquals(4, findings.get(0).lanes());
        assertEquals(4, findings.get(0).elementSize());
        // Each element is loaded by its add, so has no instructions of its own.
        assertTrue(findings.get(0).elements().stream().allMatch(List::isEmpty), describe(findings));
    }

    // StringSum.testString() over Latin-1 text, unrolled 16 times by C2 on JDK 25: on x86,
    // two of the loaded bytes are spilled to the stack and added from there.
    @ParameterizedTest
    @EnumSource(Architecture.class)
    void findsTheStringSum(Architecture architecture) {
        Listing listing = architecture.load("string-latin1.tsv");
        List<MissedReductionVectorisation> findings = apply(architecture, listing);
        assertEquals(1, findings.size(), describe(findings));
        MissedReductionVectorisation sum = findings.get(0);
        assertEquals(architecture == Architecture.AARCH64 ? "add w" : "add d", sum.operation());
        assertEquals(16, sum.lanes());
        assertEquals(1, sum.elementSize());
        assertTrue(sum.samples() * 10 >= listing.total() * 9, describe(findings));
        if (architecture == Architecture.X86) {
            assertTrue(sum.elements().stream().flatMap(List::stream)
                    .anyMatch(instruction -> instruction.operands().contains("[rsp")), describe(findings));
        }
    }

    // StringSum.testString() after charAt saw UTF-16 text: not unrolled, a chain of one add.
    @ParameterizedTest
    @EnumSource(Architecture.class)
    void ignoresTheStringSumThatWasNotUnrolled(Architecture architecture) {
        Listing listing = architecture.load("string-utf16.tsv");
        assertEquals(List.of(), apply(architecture, listing));
        assertEquals(List.of(), new MissedReductionVectorisationRule(architecture.vectorisation)
                .apply(listing.code(), architecture.registers));
    }

    // StringSum.testStringBuilder() after charAt saw UTF-16 text: C2 unswitched the loop on
    // the coder and unrolled both copies, bytes and chars. Only the first ran.
    @ParameterizedTest
    @EnumSource(Architecture.class)
    void findsBothCopiesOfTheStringBuilderSum(Architecture architecture) {
        Listing listing = architecture.load("builder-utf16.tsv");
        List<MissedReductionVectorisation> sampled = apply(architecture, listing);
        assertEquals(1, sampled.size(), describe(sampled));
        assertEquals(1, sampled.get(0).elementSize());
        List<MissedReductionVectorisation> all = new MissedReductionVectorisationRule(architecture.vectorisation)
                .apply(listing.code(), architecture.registers);
        assertEquals(List.of(1, 2), all.stream().map(MissedReductionVectorisation::elementSize).sorted().toList(),
                describe(all));
        assertTrue(all.stream().allMatch(finding -> finding.lanes() == 16), describe(all));
    }

    // sum += data[i] over ints: unrolled 16 times, not vectorised, on both.
    @ParameterizedTest
    @EnumSource(Architecture.class)
    void findsTheIntArraySum(Architecture architecture) {
        List<MissedReductionVectorisation> findings = apply(architecture, architecture.load("sum.tsv"));
        assertEquals(1, findings.size(), describe(findings));
        assertEquals(16, findings.get(0).lanes());
        assertEquals(4, findings.get(0).elementSize());
    }

    // Reductions the rule leaves alone: a floating-point sum, a hash (multiply and add), a
    // prefix sum, and conditional sums, each updated on one branch of an if or a switch.
    @Test
    void leavesOtherRecurrencesAlone() {
        for (String resource : List.of("daxpy-sum.tsv", "hash-code-tied.tsv", "if-else-random.tsv",
                "if-else-sorted.tsv", "switch-sorted.tsv", "switch-random.tsv")) {
            List<MissedReductionVectorisation> findings = apply(Architecture.AARCH64, Architecture.AARCH64.load(resource));
            assertEquals(List.of(), findings, resource);
        }
        for (String resource : List.of("daxpy-sum.tsv", "hash-code.tsv", "delta-decode.tsv", "if-else-random.tsv",
                "switch-random.tsv")) {
            List<MissedReductionVectorisation> findings = apply(Architecture.X86, Architecture.X86.load(resource));
            assertEquals(List.of(), findings, "x86/" + resource);
        }
    }
}
