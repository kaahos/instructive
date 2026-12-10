package instructive.analyse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import instructive.analyse.x86.X86InstructionShapes;
import instructive.analyse.aarch64.Aarch64InstructionShapes;
import instructive.disassemble.Instruction;
import instructive.disassemble.aarch64.Aarch64Disassembler;
import instructive.disassemble.x86.X86Disassembler;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class InstructionCostsTest {

    // An AArch64 instruction from its word, checking it is what the test means.
    private static Instruction a64(int word, String text) {
        Instruction instruction = new Aarch64Disassembler().decode(word, 0x1000);
        assertEquals(text, instruction.text());
        return instruction;
    }

    // An x86-64 instruction from its bytes, checking it is what the test means.
    static Instruction x86(String hex, String text) {
        Instruction instruction = new X86Disassembler().decode(java.util.HexFormat.of().parseHex(hex), 0, 0x1000);
        assertEquals(text, instruction.text());
        return instruction;
    }

    private static InstructionCosts costs(String cpu) {
        return InstructionCosts.forCpu(cpu).orElseThrow(() -> new AssertionError("no table for " + cpu));
    }

    @Test
    void aarch64Shapes() {
        InstructionShapes shapes = new Aarch64InstructionShapes();
        assertEquals("sdiv W, W, W", shapes.generic("sdiv w22, w25, w3"));
        assertEquals("add X, X, X, lsl #I", shapes.generic("add x5, x10, x11, lsl #1"));
        assertEquals("add X, X, X, lsl #1", shapes.specific("add x5, x10, x11, lsl #1"));
        assertEquals("eor X, X'1, X'1", shapes.specific("eor x0, x1, x1"));
        assertEquals("eor W'1, W'1, W", shapes.specific("eor w1, w1, w2"));
        assertEquals("str XZR, [X, #0x10]", shapes.specific("str xzr, [sp, #0x10]"));
        assertEquals("str X, [X, #I]", shapes.generic("str xzr, [sp, #0x10]"));
        assertEquals("ldr W, L", shapes.generic("ldr w8, 0xffff93f635ac"));
        assertEquals("b.ne L", shapes.specific("b.ne 0xffff93f63598"));
        assertEquals("csel W, W, W, C", shapes.generic("csel w0, w1, w2, lt"));
        assertEquals("fmla V.4s, V.4s, V.s[I]", shapes.generic("fmla v0.4s, v1.4s, v2.s[1]"));
        assertEquals("ld1w { Z.s }, P/z, [X, X, lsl #I]", shapes.generic("ld1w { z16.s }, p7/z, [x1, x2, lsl #2]"));
        assertEquals("fmov D, #I", shapes.generic("fmov d0, #1.50000000"));
        assertEquals("ret", shapes.generic("ret"));
    }

    @Test
    void x86Shapes() {
        InstructionShapes shapes = new X86InstructionShapes();
        assertEquals("idiv R32", shapes.generic("idiv ebx"));
        assertEquals("xor R32'1, R32'1", shapes.specific("xor eax, eax"));
        assertEquals("xor R32, R32", shapes.specific("xor eax, ebx"));
        assertEquals("add R32, dword ptr [M]", shapes.generic("add eax, dword ptr [rbx + 4*rcx - 0x10]"));
        assertEquals("add R32, dword ptr [B + 4*X + D]", shapes.specific("add eax, dword ptr [rbx + 4*rcx - 0x10]"));
        assertEquals("lea R64, [B + 8*X + D]", shapes.specific("lea r11, [rdx + 8*rdi + 0x10]"));
        assertEquals("mov R64, qword ptr [rip + D]", shapes.specific("mov rax, qword ptr [rip + 0x1234]"));
        assertEquals("lock cmpxchg qword ptr [M], R64", shapes.generic("lock cmpxchg qword ptr [rsi + 0x10], rcx"));
        assertEquals("imul R64, R64, I", shapes.generic("imul r10, r10, 0x51eb851f"));
        assertEquals("shl R32, R8", shapes.generic("shl eax, cl"));
        assertEquals("jne L", shapes.generic("jne 0x7f00"));
        assertEquals("call L", shapes.specific("call 0x7f00"));
        assertEquals("vaddps ZMM {K} {z}, ZMM, ZMM", shapes.generic("vaddps zmm1 {k1} {z}, zmm2, zmm3"));
        assertEquals("mov R64'1, R64'1", shapes.specific("mov r8, r8"));
        assertEquals("movzx R32'1, R8'1", shapes.specific("movzx eax, al"));
        assertEquals("ret", shapes.generic("ret"));
    }

    @Test
    void divisionIsSlowAndAddIsNot() {
        InstructionCosts n1 = costs("neoverse-n1");
        InstructionCosts.Cost sdiv = n1.of(a64(0x1AC20C20, "sdiv w0, w1, w2")).orElseThrow();
        assertEquals(12, sdiv.latency());
        assertEquals(5.0, sdiv.reciprocalThroughput());
        InstructionCosts.Cost add = n1.of(a64(0x8B020020, "add x0, x1, x2")).orElseThrow();
        assertEquals(1, add.latency());
        assertTrue(add.reciprocalThroughput() < 1);
        assertFalse(add.mayLoad());
        assertTrue(n1.of(a64(0xF9400420, "ldr x0, [x1, #0x8]")).orElseThrow().mayLoad());
        assertEquals("neoverse-n1", n1.cpu());
        assertEquals("aarch64", n1.architecture());
        assertTrue(n1.dispatchWidth() > 0);

        InstructionCosts skylake = costs("skylake");
        InstructionCosts.Cost idiv = skylake.of(x86("f7f9", "idiv ecx")).orElseThrow();
        assertTrue(idiv.latency() > 20, "idiv latency " + idiv.latency());
        assertTrue(skylake.of(x86("f20f5ec1", "divsd xmm0, xmm1")).orElseThrow().reciprocalThroughput() >= 4);
        assertTrue(skylake.of(x86("03448b10", "add eax, dword ptr [rbx + 4*rcx + 0x10]")).orElseThrow().mayLoad());
    }

    @Test
    void specificShapesOverrideGenericOnes() {
        // A zeroing idiom breaks the dependency on its source.
        InstructionCosts skylake = costs("skylake");
        Instruction xor = x86("31c0", "xor eax, eax");
        assertNotEquals(skylake.of(x86("31d8", "xor eax, ebx")), skylake.of(xor));
        assertEquals(0, skylake.of(xor).orElseThrow().latency());
        assertEquals(0, skylake.of(x86("4531c0", "xor r8d, r8d")).orElseThrow().latency());
        assertTrue(skylake.of(x86("4131c0", "xor r8d, eax")).orElseThrow().latency() > 0);
        // Neoverse N1 shifts of up to 4 for free, not more.
        InstructionCosts n1 = costs("neoverse-n1");
        assertEquals(1, n1.of(a64(0x8B020420, "add x0, x1, x2, lsl #1")).orElseThrow().latency());
        assertEquals(2, n1.of(a64(0x8B1FD820, "add x0, x1, xzr, lsl #54")).orElseThrow().latency());
    }

    @Test
    void cpusSharingAModelShareATable() {
        assertEquals("apple-m1", costs("apple-m4").model());
        assertEquals("apple-m4", costs("apple-m4").cpu());
        assertEquals("neoverse-n1", costs("cortex-a76").model());
        assertEquals("znver4", costs("znver5").model());
        assertEquals("znver3", costs("znver3").model());
        assertTrue(InstructionCosts.forCpu("pentium4").isEmpty());
        Map<String, String> cpus = InstructionCosts.cpus();
        assertEquals("aarch64", cpus.get("apple-m2"));
        assertEquals("x86_64", cpus.get("icelake-server"));
    }

    // The listings are real C2 code: nearly every instruction in them should have a cost
    // on every table of its architecture. What has none: SVE on cores without it, and what
    // LLVM doesn't schedule (system instructions, hints).
    @ParameterizedTest
    @EnumSource(Architecture.class)
    void listingsHaveCosts(Architecture architecture) throws IOException, URISyntaxException {
        Path directory = Path.of(InstructionCostsTest.class.getResource("/instructive/analyse/"
                + architecture.directory).toURI());
        List<String> listings;
        try (Stream<Path> files = Files.list(directory)) {
            listings = files.map(file -> file.getFileName().toString()).filter(name -> name.endsWith(".tsv"))
                    .sorted().toList();
        }
        String arch = architecture == Architecture.AARCH64 ? "aarch64" : "x86_64";
        for (Map.Entry<String, String> cpu : InstructionCosts.cpus().entrySet()) {
            if (!cpu.getValue().equals(arch)) {
                continue;
            }
            InstructionCosts costs = costs(cpu.getKey());
            int decoded = 0;
            int costed = 0;
            for (String listing : listings) {
                for (Instruction instruction : architecture.load(listing).code()) {
                    if (instruction.isDecoded() && !instruction.mnemonic().startsWith("nop")
                            && !instruction.mnemonic().startsWith("hlt") && !instruction.mnemonic().equals("udf")) {
                        decoded++;
                        if (costs.of(instruction).isPresent()) {
                            costed++;
                        }
                    }
                }
            }
            assertTrue(costed >= 0.97 * decoded, cpu.getKey() + ": " + costed + " of " + decoded + " costed");
        }
    }
}
