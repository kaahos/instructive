package instructive.analyse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import instructive.disassemble.Instruction;
import instructive.disassemble.RegisterModel;
import instructive.disassemble.aarch64.Aarch64RegisterModel;
import java.util.List;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class FailedCheckRuleTest {
    private static final long BASE = Listing.BASE;

    private final Aarch64RegisterModel registers = new Aarch64RegisterModel();
    private final RegisterModel x86Registers = Architecture.X86.registers;

    @Test
    void findsTheNullCheckAfterANull() {
        // boxes[i].value, after compiled code threw a NullPointerException 5 times: each
        // element's reference is tested, in the pre-loop, the 4 copies of the unrolled loop and the post-loop,
        // and all branch to one throw.
        Listing method = Listing.load("sum-boxes-after-null.tsv");
        List<FailedCheck> checks = new FailedCheckRule(Architecture.AARCH64.checks).apply(method.code(), registers, method::count);
        assertEquals(1, checks.size(), () -> describe(checks));
        FailedCheck check = checks.get(0);
        assertEquals(FailedCheck.Kind.NULL_CHECK, check.kind());
        assertEquals(FailedCheck.Failure.THROW, check.failure());
        assertTrue(check.trapRequest().isEmpty());
        assertEquals(List.of("cbz w13", "cbz w15", "cbz w17", "cbz w16", "cbz w18", "cbz w11"),
                check.checks().stream().map(i -> i.mnemonic() + " " + i.operands().split(",")[0]).toList());
        assertEquals(BASE + 0x10c, check.failurePath());
        assertTrue(check.inLoop());
        assertEquals(95, check.samples());
    }

    @Test
    void findsNoNullChecksWhenNoneHaveFailed() {
        Listing method = Listing.load("sum-boxes.tsv");
        assertTrue(new FailedCheckRule(Architecture.AARCH64.checks).apply(method.code(), registers, method::count).isEmpty());
    }

    @Test
    void findsTheRangeCheckAfterAnOverflow() {
        // a[i] for i < n, after compiled code was called once with n past the end: the
        // main loop is still
        // unchecked (C2 clamps its limit to the length), but the code before it tests for
        // an empty array and the post-loop checks each index, throwing.
        Listing method = Listing.load("sum-range-after-overflow.tsv");
        List<FailedCheck> checks = new FailedCheckRule(Architecture.AARCH64.checks).apply(method.code(), registers, method::count);
        assertEquals(1, checks.size(), () -> describe(checks));
        FailedCheck check = checks.get(0);
        assertEquals(FailedCheck.Kind.RANGE_CHECK, check.kind());
        assertEquals(FailedCheck.Failure.THROW, check.failure());
        assertEquals(List.of("cbz w15", "b.hs"),
                check.checks().stream().map(i -> i.mnemonic().startsWith("cb") ? i.mnemonic() + " " + i.operands().split(",")[0] : i.mnemonic()).toList());
        assertEquals(BASE + 0x174, check.failurePath());
        // Cold: the checked code runs a few iterations per call.
        assertTrue(check.samples() <= 2);
    }

    @Test
    void findsNoRangeChecksWhenNoneHaveFailed() {
        // The loop's checks are replaced by predicates before it, which trap with a
        // predicate reason: eliminated checks.
        Listing method = Listing.load("sum-range.tsv");
        assertTrue(new FailedCheckRule(Architecture.AARCH64.checks).apply(method.code(), registers, method::count).isEmpty());
    }

    @Test
    void findsRangeChecksALoopKept() {
        // c[i] = a[i] + b[i] with limit(a) in the condition: not a counted loop, so each
        // array's check stays in it, trapping with reason range_check.
        Listing method = Listing.load("add-with-call-in-condition.tsv");
        List<FailedCheck> checks = new FailedCheckRule(Architecture.AARCH64.checks).apply(method.code(), registers, method::count);
        assertEquals(1, checks.size(), () -> describe(checks));
        FailedCheck check = checks.get(0);
        assertEquals(FailedCheck.Kind.RANGE_CHECK, check.kind());
        assertEquals(FailedCheck.Failure.TRAP, check.failure());
        assertEquals(-0x1c, check.trapRequest().getAsInt());
        assertEquals(FailedCheckRule.REASON_RANGE_CHECK, check.trapReason().getAsInt());
        assertEquals(3, check.trapAction().getAsInt()); // make_not_entrant
        assertEquals(List.of(BASE + 0x90, BASE + 0x9c, BASE + 0xac),
                check.checks().stream().map(Instruction::address).toList());
        assertEquals(43, check.samples());
    }

    @Test
    void ignoresNullChecksThatTrap() {
        // Iterating a LinkedList, each item is tested for null before its class check: a
        // cast lets null through, so the test can't be folded into a load. It traps with
        // reason null_check, C2 speculating it's never null; no null was seen.
        Listing method = Listing.load("linked-list-sum.tsv");
        assertTrue(new FailedCheckRule(Architecture.AARCH64.checks).apply(method.code(), registers, method::count).isEmpty());
        assertTrue(new FailedCheckRule(Architecture.AARCH64.checks).apply(Listing.load("array-list-sum.tsv").code(), registers).isEmpty());
    }

    @Test
    void ignoresKernelsWithoutChecks() {
        for (String listing : List.of("add.tsv", "sum.tsv", "linked-list-sum-shifted.tsv")) {
            assertTrue(new FailedCheckRule(Architecture.AARCH64.checks).apply(Listing.load(listing).code(), registers).isEmpty(), listing);
        }
        assertTrue(new FailedCheckRule(Architecture.AARCH64.checks).apply(Listing.decode(LongDependencyChainRuleTest.HASH_LOOP), registers).isEmpty());
        assertFalse(new FailedCheckRule(Architecture.AARCH64.checks).apply(Listing.load("sum-with-call-in-condition.tsv").code(), registers).isEmpty());
    }

    @Test
    void findsTheNullCheckAfterANullOnX86() {
        // test r, r then je per element, in the pre-loop, the 4 copies of the unrolled
        // loop and the post-loop, all to one throw: movabs rsi, exception; add rsp; pop rbp; jmp.
        Listing method = Architecture.X86.load("sum-boxes-after-null.tsv");
        List<FailedCheck> checks = new FailedCheckRule(Architecture.X86.checks).apply(method.code(), x86Registers, method::count);
        assertEquals(1, checks.size(), () -> describe(checks));
        FailedCheck check = checks.get(0);
        assertEquals(FailedCheck.Kind.NULL_CHECK, check.kind());
        assertEquals(FailedCheck.Failure.THROW, check.failure());
        assertEquals(List.of(0x3d, 0x88, 0x92, 0x9b, 0xa4, 0xe0),
                check.checks().stream().map(i -> (int) (i.address() - BASE)).toList());
        assertTrue(check.checks().stream().allMatch(i -> i.mnemonic().equals("je")));
        assertEquals(BASE + 0xf0, check.failurePath());
        assertTrue(check.inLoop());
        assertEquals(96, check.samples());
        assertTrue(new FailedCheckRule(Architecture.X86.checks).apply(Architecture.X86.load("sum-boxes.tsv").code(), x86Registers)
                .isEmpty());
    }

    @Test
    void findsTheRangeCheckAfterAnOverflowOnX86() {
        // The empty-array test (test r8d, r8d then jbe) and the post-loop's
        // cmp ebx, r8d then jae, to one throw: like cbz and b.hs on AArch64.
        Listing method = Architecture.X86.load("sum-range-after-overflow.tsv");
        List<FailedCheck> checks = new FailedCheckRule(Architecture.X86.checks).apply(method.code(), x86Registers, method::count);
        assertEquals(1, checks.size(), () -> describe(checks));
        FailedCheck check = checks.get(0);
        assertEquals(FailedCheck.Kind.RANGE_CHECK, check.kind());
        assertEquals(FailedCheck.Failure.THROW, check.failure());
        assertEquals(List.of("jbe", "jae"), check.checks().stream().map(Instruction::mnemonic).toList());
        assertEquals(BASE + 0x10b, check.failurePath());
        assertTrue(check.samples() <= 2);
        // On JDK 17 the pre-loop and the post-loop compare each index instead.
        Listing jdk17 = Architecture.X86.load("sum-range-after-overflow-jdk17.tsv");
        List<FailedCheck> jdk17Checks = new FailedCheckRule(Architecture.X86.checks).apply(jdk17.code(), x86Registers, jdk17::count);
        assertEquals(1, jdk17Checks.size(), () -> describe(jdk17Checks));
        assertEquals(List.of("cmp ecx, r8d", "cmp ecx, r8d"), jdk17Checks.get(0).checks().stream()
                .map(i -> jdk17.code().get(jdk17.code().indexOf(i) - 1).text()).toList());
        assertTrue(new FailedCheckRule(Architecture.X86.checks).apply(Architecture.X86.load("sum-range.tsv").code(), x86Registers)
                .isEmpty());
    }

    @Test
    void findsRangeChecksALoopKeptOnX86() {
        // Each array's cmp ebp, length then jae, to a trap: mov esi, 0xffffffe4 (-0x1c) then call.
        Listing method = Architecture.X86.load("add-with-call-in-condition.tsv");
        List<FailedCheck> checks = new FailedCheckRule(Architecture.X86.checks).apply(method.code(), x86Registers, method::count);
        assertEquals(1, checks.size(), () -> describe(checks));
        FailedCheck check = checks.get(0);
        assertEquals(FailedCheck.Kind.RANGE_CHECK, check.kind());
        assertEquals(FailedCheck.Failure.TRAP, check.failure());
        assertEquals(-0x1c, check.trapRequest().getAsInt());
        assertEquals(FailedCheckRule.REASON_RANGE_CHECK, check.trapReason().getAsInt());
        assertEquals(List.of(BASE + 0x7e, BASE + 0x87, BASE + 0x90), check.checks().stream().map(Instruction::address).toList());
        assertEquals(52, check.samples());
    }

    @Test
    void ignoresX86KernelsWithoutChecks() {
        for (String listing : List.of("add.tsv", "sum.tsv", "linked-list-sum.tsv", "array-list-sum.tsv")) {
            assertTrue(new FailedCheckRule(Architecture.X86.checks).apply(Architecture.X86.load(listing).code(), x86Registers).isEmpty(),
                    listing);
        }
        assertFalse(new FailedCheckRule(Architecture.X86.checks)
                .apply(Architecture.X86.load("sum-with-call-in-condition.tsv").code(), x86Registers).isEmpty());
    }

    private static String describe(List<FailedCheck> checks) {
        return checks.stream()
                .map(check -> String.format("%s %s -> +0x%x: %s", check.kind(), check.failure(), check.failurePath() - BASE,
                        check.checks().stream().map(i -> String.format("+0x%x %s", i.address() - BASE, i.text())).toList()))
                .collect(Collectors.joining("\n"));
    }
}
