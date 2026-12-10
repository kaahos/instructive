package instructive.analyse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import instructive.disassemble.Instruction;
import instructive.disassemble.aarch64.Aarch64RegisterModel;
import java.util.List;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class PointerChasingRuleTest {
    private static final long BASE = Listing.BASE;

    // i = next[i], n times: each load's result is the next load's index.
    private static final String[] INDEX_CHASE = {
        "01 d8 61 b8", // ldr w1, [x0, w1, sxtw #2]
        "42 04 00 71", // subs w2, w2, #0x1
        "c1 ff ff 54", // b.ne (to the loop start)
        "c0 03 5f d6", // ret
    };

    private final Aarch64RegisterModel registers = new Aarch64RegisterModel();

    @Test
    void findsTheChaseThroughALinkedList() {
        // Unrolled twice: each iteration loads node.next twice, the second from the first.
        Listing method = Listing.load("linked-list-sum.tsv");
        List<PointerChase> chases = new PointerChasingRule().apply(method.code(), registers, method::count);
        assertEquals(1, chases.size(), () -> describe(chases));
        PointerChase chase = chases.get(0);
        assertEquals(BASE + 0x104, chase.loopHeader());
        assertEquals("x16", chase.carriedRegister());
        assertEquals(List.of("ldr w17, [x16, #0x10]", "ldr w16, [x17, #0x10]"), texts(chase.cycle()));
        assertEquals(chase.cycle(), chase.loads());
        // Each node's item, the item's class (checked before unboxing) and its value.
        assertEquals(List.of(
                "ldr w14, [x16, #0xc]", "ldr w3, [x14, #0x8]", "ldr w14, [x14, #0xc]",
                "ldr w2, [x17, #0xc]", "ldr w3, [x2, #0x8]", "ldr w2, [x14, #0xc]"), texts(chase.dereferences()));
        // The class check of the first item has more than half the samples.
        assertEquals(56, method.count(method.at(0x10c)));
        // All but the loop counter's depend on the chase.
        assertEquals(92, chase.chaseSamples());
        assertEquals(98, chase.samples());
    }

    @Test
    void findsTheChaseInAnOnStackReplacement() {
        // The loop inlined into main and compiled on stack replacement: the code starts with
        // brk #0, which nothing reaches, so the body is a root of its own. The loop is
        // rotated, entered at +0x184 from +0x218, and unrolled twice.
        Listing method = Listing.load("linked-list-sum-osr.tsv");
        List<PointerChase> chases = new PointerChasingRule().apply(method.code(), registers, method::count);
        assertEquals(1, chases.size(), () -> describe(chases));
        PointerChase chase = chases.get(0);
        assertEquals(BASE + 0x184, chase.loopHeader());
        assertEquals(List.of("lsl x13, x2, #3", "ldr w1, [x13, #0x10]", "lsl x15, x1, #3", "ldr w2, [x15, #0x10]"),
                texts(chase.cycle()));
    }

    @Test
    void countsSamplesThatSkidPastTheLoads() {
        // The same loop on a different CPU: the stalled loads' samples land on the
        // instructions waiting for them (cmp w3, w13 after the class word's load, and so
        // on), not on the loads. They depend on the chase, so they count.
        Listing method = Listing.load("linked-list-sum-skid.tsv");
        List<PointerChase> chases = new PointerChasingRule().apply(method.code(), registers, method::count);
        assertEquals(1, chases.size(), () -> describe(chases));
        PointerChase chase = chases.get(0);
        assertEquals(List.of("ldr w17, [x16, #0x10]", "ldr w16, [x17, #0x10]"), texts(chase.cycle()));
        assertEquals(20, method.count(method.at(0x110)));  // cmp w3, w13
        assertEquals(99, chase.samples());
        // All but the loop counter's: mov w5, w6 (1) and add w6, w5, #0x2 (2).
        assertEquals(96, chase.chaseSamples());
    }

    @Test
    void followsDecodedCompressedReferences() {
        // With a heap needing shifted compressed oops, each reference is decoded before
        // it is used as an address: the cycle includes the lsl.
        Listing method = Listing.load("linked-list-sum-shifted.tsv");
        List<PointerChase> chases = new PointerChasingRule().apply(method.code(), registers, method::count);
        assertEquals(1, chases.size(), () -> describe(chases));
        PointerChase chase = chases.get(0);
        assertEquals(List.of("lsl x17, x1, #3", "ldr w12, [x17, #0x10]", "lsl x5, x12, #3", "ldr w1, [x5, #0x10]"),
                texts(chase.cycle()));
        assertEquals(List.of("ldr w12, [x17, #0x10]", "ldr w1, [x5, #0x10]"), texts(chase.loads()));
        assertEquals(6, chase.dereferences().size());
    }

    @Test
    void leavesAnArrayWalkAlone() {
        // ArrayList's elements are loaded from addresses computed from an index, not
        // from each other.
        Listing method = Listing.load("array-list-sum.tsv");
        assertTrue(new PointerChasingRule().apply(method.code(), registers, method::count).isEmpty());
        assertTrue(new PointerChasingRule().apply(method.code(), registers).isEmpty());
    }

    @Test
    void leavesLoopsWithoutLoadsOnTheirRecurrencesAlone() {
        assertTrue(new PointerChasingRule().apply(Listing.decode(LongDependencyChainRuleTest.HASH_LOOP), registers).isEmpty());
        assertTrue(new PointerChasingRule().apply(Listing.decode(LongDependencyChainRuleTest.DELTA_LOOP), registers).isEmpty());
        assertTrue(new PointerChasingRule().apply(Listing.load("add.tsv").code(), registers).isEmpty());
    }

    @Test
    void findsAChaseThroughAnIndex() {
        List<PointerChase> chases = new PointerChasingRule().apply(Listing.decode(INDEX_CHASE), registers);
        assertEquals(1, chases.size());
        assertEquals("x1", chases.get(0).carriedRegister());
        assertEquals(List.of("ldr w1, [x0, w1, sxtw #2]"), texts(chases.get(0).cycle()));
    }

    @Test
    void leavesColdLoopsAlone() {
        // The linked list's post-loop, one node per iteration, chases too, but is cold;
        // without samples it is reported as well.
        Listing method = Listing.load("linked-list-sum.tsv");
        List<PointerChase> all = new PointerChasingRule().apply(method.code(), registers);
        assertEquals(2, all.size(), () -> describe(all));
        assertEquals(1, new PointerChasingRule().apply(method.code(), registers, method::count).size());
    }

    @Test
    void findsTheChaseThroughALinkedListOnX86() {
        // The same loop on x86-64, unrolled twice. The heap needs no shift, so the
        // compressed next pointers are addresses as loaded.
        Architecture x86 = Architecture.X86;
        Listing method = x86.load("linked-list-sum.tsv");
        List<PointerChase> chases = new PointerChasingRule().apply(method.code(), x86.registers, method::count);
        assertEquals(1, chases.size(), () -> describe(chases));
        PointerChase chase = chases.get(0);
        assertEquals(BASE + 0xf4, chase.loopHeader());
        assertEquals("r11", chase.carriedRegister());
        assertEquals(List.of("mov edi, dword ptr [r11 + 0x10]", "mov r11d, dword ptr [rdi + 0x10]"), texts(chase.cycle()));
        assertEquals(chase.cycle(), chase.loads());
        // Each node's item and the item's class word. The values are added straight from
        // memory (add eax, dword ptr [rbx + 0xc]): not loads of their own.
        assertEquals(List.of(
                "mov r9d, dword ptr [r11 + 0xc]", "mov r13d, dword ptr [r9 + 0x8]",
                "mov ebx, dword ptr [rdi + 0xc]", "mov edx, dword ptr [rbx + 0x8]"), texts(chase.dereferences()));
        assertEquals(99, chase.samples());
        // Not the loop counter's, nor the 45 on the back-edge's jl.
        assertEquals(52, chase.chaseSamples());
        // Without samples, the cold post-loop's chase too, which moves the pointer
        // through ebp.
        List<PointerChase> all = new PointerChasingRule().apply(method.code(), x86.registers);
        assertEquals(2, all.size(), () -> describe(all));
        assertEquals(List.of("mov ebp, dword ptr [r11 + 0x10]", "mov r11d, ebp"), texts(all.get(1).cycle()));
    }

    @Test
    void leavesAnArrayWalkAloneOnX86() {
        Architecture x86 = Architecture.X86;
        Listing method = x86.load("array-list-sum.tsv");
        assertTrue(new PointerChasingRule().apply(method.code(), x86.registers, method::count).isEmpty());
        assertTrue(new PointerChasingRule().apply(method.code(), x86.registers).isEmpty());
    }

    @Test
    void leavesLoopsWithoutLoadsOnTheirRecurrencesAloneOnX86() {
        // The hash and delta decoding recurrences read memory, but through loads folded
        // into their adds, addressed from the index, not from the carried value.
        Architecture x86 = Architecture.X86;
        for (String resource : List.of("hash-code.tsv", "delta-decode.tsv", "delta-encode.tsv")) {
            assertTrue(new PointerChasingRule().apply(x86.load(resource).code(), x86.registers).isEmpty(), resource);
        }
    }

    @Test
    void findsAChaseThroughAnIndexOnX86() {
        Architecture x86 = Architecture.X86;
        List<Instruction> code = Listing.decode(x86.disassembler,
                "8b 04 87", // mov eax, dword ptr [rdi + 4*rax]
                "ff c9", // dec ecx
                "75 f9", // jne 0x1000
                "c3"); // ret
        List<PointerChase> chases = new PointerChasingRule().apply(code, x86.registers);
        assertEquals(1, chases.size());
        assertEquals("rax", chases.get(0).carriedRegister());
        assertEquals(List.of("mov eax, dword ptr [rdi + 4*rax]"), texts(chases.get(0).cycle()));
    }

    private static List<String> texts(List<Instruction> instructions) {
        return instructions.stream().map(Instruction::text).toList();
    }

    private static String describe(List<PointerChase> chases) {
        return chases.stream()
                .map(chase -> String.format("+0x%x via %s: %s; dereferences %s", chase.loopHeader() - BASE,
                        chase.carriedRegister(), texts(chase.cycle()), texts(chase.dereferences())))
                .collect(Collectors.joining("\n"));
    }
}
