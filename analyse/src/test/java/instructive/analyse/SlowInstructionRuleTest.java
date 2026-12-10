package instructive.analyse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import instructive.disassemble.Instruction;
import java.util.BitSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The AArch64 listings were recorded on an M2 (macOS, JDK 25) except {@code
 * slow-sqrt-sum-jdk17.tsv} (Linux in Docker on the M2) and are tested with the costs of the
 * cores they ran on, and others. The x86 listings ran under Rosetta 2, whose samples land
 * where the translated code stalls, not where an x86 core's would, so they are tested with
 * no threshold on the slow instructions' share of the samples.
 */
class SlowInstructionRuleTest {

    private static InstructionCosts costs(String cpu) {
        return InstructionCosts.forCpu(cpu).orElseThrow();
    }

    private static List<SlowInstructions> apply(Architecture architecture, String listing, String cpu) {
        return apply(architecture, listing, new SlowInstructionRule(costs(cpu)));
    }

    private static List<SlowInstructions> apply(Architecture architecture, String listing, SlowInstructionRule rule) {
        Listing code = architecture.load(listing);
        return rule.apply(code.code(), architecture.registers, code::count);
    }

    // Rosetta's samples: hot regions only.
    private static SlowInstructionRule translated(String cpu) {
        return new SlowInstructionRule(costs(cpu), SlowInstructionRule.DEFAULT_MINIMUM_REGION_SHARE, 0);
    }

    private static String describe(List<SlowInstructions> findings) {
        return findings.stream().map(found -> found.header() + ": " + found.slowSamples() + "/" + found.samples()
                        + " rec " + found.recurrenceLatency() + " unit " + found.busiestUnit() + " " + found.unitCycles()
                        + " " + found.instructions().stream().map(slow -> slow.instruction().text())
                                .collect(Collectors.joining(", ")))
                .collect(Collectors.joining("\n"));
    }

    private static List<String> mnemonics(SlowInstructions found) {
        return found.instructions().stream().map(slow -> slow.instruction().mnemonic()).distinct().toList();
    }

    @Test
    void divisionMakesALoopThroughputBound() {
        List<SlowInstructions> findings = apply(Architecture.AARCH64, "slow-divide.tsv", "apple-m2");
        assertEquals(1, findings.size(), describe(findings));
        SlowInstructions found = findings.get(0);
        assertTrue(found.inLoop());
        assertEquals(List.of("sdiv"), mnemonics(found));
        // Unrolled 4 times: a divide per element, each 10 cycles of the one divider, and no
        // iteration waits for another's.
        assertEquals(4, found.instructions().size());
        assertTrue(found.instructions().stream().allMatch(slow -> slow.lowThroughput() && !slow.onRecurrence()));
        assertEquals("CyUnitIntDiv", found.busiestUnit());
        assertEquals(40, found.unitCycles(), 1e-9);
        assertTrue(found.unitCycles() > found.recurrenceLatency());
        assertEquals(found.unitCycles(), found.boundCycles(), 1e-9);
        // Half the loop's samples on the divides and the instructions just after them.
        assertTrue(found.share() >= 0.4, describe(findings));
    }

    @Test
    void divisionOnTheCarriedCycleMakesALoopLatencyBound() {
        List<SlowInstructions> findings = apply(Architecture.AARCH64, "slow-remainder-chain.tsv", "apple-m2");
        assertEquals(1, findings.size(), describe(findings));
        SlowInstructions found = findings.get(0);
        assertEquals(8, found.instructions().size());
        assertTrue(found.instructions().stream().allMatch(SlowInstructions.Slow::onRecurrence));
        // sdiv, msub, lsl, sub, add per element, unrolled 8 times: 19 cycles each.
        assertEquals(152, found.recurrenceLatency());
        assertEquals(found.recurrenceLatency(), found.boundCycles(), 1e-9);
        assertTrue(found.share() >= 0.9, describe(findings));
    }

    @Test
    void squareRootsShareOneUnit() {
        List<SlowInstructions> findings = apply(Architecture.AARCH64, "slow-sqrt-sum.tsv", "apple-m2");
        assertEquals(1, findings.size(), describe(findings));
        SlowInstructions found = findings.get(0);
        assertEquals(List.of("fsqrt"), mnemonics(found));
        assertTrue(found.busiestUnit().startsWith("CyUnitFloatDiv"), found.busiestUnit());
        assertTrue(found.unitCycles() > found.recurrenceLatency());
        // On the carried cycle instead.
        List<SlowInstructions> chain = apply(Architecture.AARCH64, "slow-sqrt-chain.tsv", "apple-m2");
        assertEquals(1, chain.size(), describe(chain));
        assertTrue(chain.get(0).instructions().stream().allMatch(SlowInstructions.Slow::onRecurrence));
        assertTrue(chain.get(0).recurrenceLatency() > chain.get(0).unitCycles());
    }

    @Test
    void findsDivisionOutsideLoops() {
        List<SlowInstructions> findings = apply(Architecture.AARCH64, "slow-remainders.tsv", "apple-m2");
        assertEquals(1, findings.size(), describe(findings));
        assertFalse(findings.get(0).inLoop());
        assertEquals(-1, findings.get(0).header());
        assertEquals(3, findings.get(0).instructions().size());
        // The bounds follow the path from the method's entry, not from the padding after
        // its stubs (where reverse postorder starts): three sdiv, one per 10 cycles.
        assertEquals(30, findings.get(0).unitCycles(), 0.001);
        assertTrue(findings.get(0).busiestUnit().startsWith("CyUnitIntDiv"), findings.get(0).busiestUnit());
    }

    @Test
    void leavesCheapLoopsAlone() {
        assertTrue(apply(Architecture.AARCH64, "slow-multiply-sum.tsv", "apple-m2").isEmpty());
        assertTrue(apply(Architecture.X86, "slow-multiply-sum.tsv", translated("skylake")).isEmpty());
        for (String listing : List.of("sum.tsv", "add.tsv", "hash-code-tied.tsv", "linked-list-sum.tsv", "hash-map-lookup.tsv")) {
            assertTrue(apply(Architecture.AARCH64, listing, "neoverse-n1").isEmpty(), listing);
        }
    }

    // What is slow depends on the core: N1 multiply-accumulates take 5 cycles, and C2's
    // vectorised sum of products chains 8 of them through one accumulator per iteration.
    @Test
    void dependsOnTheCore() {
        List<SlowInstructions> n1 = apply(Architecture.AARCH64, "slow-multiply-sum.tsv", "neoverse-n1");
        assertEquals(1, n1.size(), describe(n1));
        assertEquals(List.of("mla"), mnemonics(n1.get(0)));
        assertTrue(n1.get(0).instructions().stream().allMatch(SlowInstructions.Slow::onRecurrence));
        assertTrue(apply(Architecture.AARCH64, "slow-multiply-sum.tsv", "neoverse-v2").isEmpty());
        // JDK 17 vectorises a sum of square roots: LLVM's Apple model has no cost for a
        // vector fsqrt (it falls back to 2 cycles), Neoverse's has.
        assertTrue(apply(Architecture.AARCH64, "slow-sqrt-sum-jdk17.tsv", "apple-m1").isEmpty());
        List<SlowInstructions> vector = apply(Architecture.AARCH64, "slow-sqrt-sum-jdk17.tsv", "neoverse-n1");
        assertEquals(1, vector.size(), describe(vector));
        assertTrue(vector.get(0).instructions().stream().allMatch(slow -> slow.instruction().text().matches(
                "fsqrt v\\d+\\.2d, v\\d+\\.2d")), describe(vector));
    }

    @ParameterizedTest
    @ValueSource(strings = {"skylake", "icelake-server", "znver3", "znver4"})
    void findsX86Division(String cpu) {
        List<SlowInstructions> divide = apply(Architecture.X86, "slow-divide.tsv", translated(cpu));
        assertEquals(1, divide.size(), describe(divide));
        assertEquals(List.of("idiv"), mnemonics(divide.get(0)));
        assertTrue(divide.get(0).instructions().stream().allMatch(SlowInstructions.Slow::lowThroughput));
        List<SlowInstructions> chain = apply(Architecture.X86, "slow-remainder-chain.tsv", translated(cpu));
        assertEquals(1, chain.size(), describe(chain));
        assertTrue(chain.get(0).instructions().stream().allMatch(SlowInstructions.Slow::onRecurrence));
        List<SlowInstructions> outside = apply(Architecture.X86, "slow-remainders.tsv", translated(cpu));
        assertEquals(1, outside.size(), describe(outside));
        assertFalse(outside.get(0).inLoop());
        List<SlowInstructions> sqrt = apply(Architecture.X86, "slow-sqrt-sum.tsv", translated(cpu));
        assertEquals(List.of("sqrtsd"), mnemonics(sqrt.get(0)));
        List<SlowInstructions> sqrtChain = apply(Architecture.X86, "slow-sqrt-chain.tsv", translated(cpu));
        assertTrue(sqrtChain.get(0).instructions().stream().allMatch(SlowInstructions.Slow::onRecurrence));
    }

    // A folded load doesn't make an add slow: its 5 cycles are the cache's.
    @Test
    void discountsFoldedLoads() {
        InstructionCosts skylake = costs("skylake");
        assertTrue(skylake.of(InstructionCostsTest.x86("03448b10", "add eax, dword ptr [rbx + 4*rcx + 0x10]")).orElseThrow().latency() >= 5);
        for (String listing : List.of("sum.tsv", "hash-code.tsv", "linked-list-sum.tsv", "delta-decode.tsv")) {
            assertTrue(apply(Architecture.X86, listing, new SlowInstructionRule(skylake, 0, 0)).isEmpty(), listing);
        }
    }

    // JDK 17 reduces x86 vectors with phaddd in every iteration: 3 micro-ops, two of them
    // on port 5, so one every 2 cycles on Skylake. Ice Lake's model has it at 1.
    @Test
    void findsLowThroughputShuffles() {
        List<SlowInstructions> skylake = apply(Architecture.X86, "slow-multiply-sum-jdk17.tsv", translated("skylake"));
        assertEquals(1, skylake.size(), describe(skylake));
        assertEquals(List.of("phaddd"), mnemonics(skylake.get(0)));
        assertEquals("SKLPort5", skylake.get(0).busiestUnit());
        assertTrue(apply(Architecture.X86, "slow-multiply-sum-jdk17.tsv", translated("icelake-server")).isEmpty());
    }

    // C2's 512-bit vectorised c[i] = a[i] * b[i] on a Granite Rapids CI runner: LLVM's
    // Sapphire Rapids model puts vpmulld zmm's two micro-ops on port 0, one every 2 cycles,
    // so the four multiplies keep it busy 8 of the loop's ~9 cycles per iteration. Its
    // latency (10, 13 with the folded load) isn't what's reported: no iteration waits for it.
    @Test
    void findsLowThroughputVectorMultipliesOnAvx512() {
        List<SlowInstructions> found = apply(Architecture.X86, "slow-multiply-avx512.tsv", "graniterapids");
        assertEquals(1, found.size(), describe(found));
        SlowInstructions loop = found.get(0);
        assertEquals(List.of("vpmulld"), mnemonics(loop));
        assertEquals(4, loop.instructions().size(), describe(found));
        assertTrue(loop.instructions().stream().allMatch(slow -> slow.lowThroughput() && !slow.onRecurrence()),
                describe(found));
        assertEquals("SPRPort00", loop.busiestUnit());
        assertTrue(loop.unitCycles() > loop.recurrenceLatency() && loop.unitCycles() > loop.dispatchCycles(),
                describe(found));
    }

    // On a Neoverse N2 the samples of a chain of remainders land on the add before each
    // sdiv, waiting for the previous sdiv through msub, lsl and sub: 5 instructions after
    // it, but 4 dependency steps.
    @Test
    void countsSamplesOnInstructionsWaitingForTheResult() {
        List<SlowInstructions> found = apply(Architecture.AARCH64, "slow-remainder-chain-neoverse-n2.tsv",
                "neoverse-n2");
        assertEquals(1, found.size(), describe(found));
        SlowInstructions loop = found.get(0);
        assertEquals(List.of("sdiv"), mnemonics(loop));
        assertEquals(8, loop.instructions().size(), describe(found));
        assertTrue(loop.instructions().stream().allMatch(SlowInstructions.Slow::onRecurrence), describe(found));
        assertTrue(loop.share() >= 0.9, describe(found));
    }

    // Independent calls of a method of three dependent remainders, on a Neoverse N2: the
    // core overlaps the calls, and of the method's 7 samples only one is near a division.
    // The divisions are found, but have too little of the samples to be reported.
    @Test
    void leavesDivisionsWhoseCostLandsElsewhere() {
        String listing = "slow-remainders-independent-neoverse-n2.tsv";
        assertTrue(apply(Architecture.AARCH64, listing, "neoverse-n2").isEmpty());
        List<SlowInstructions> found = apply(Architecture.AARCH64, listing,
                new SlowInstructionRule(costs("neoverse-n2"), 0, 0));
        assertEquals(1, found.size(), describe(found));
        assertFalse(found.get(0).inLoop());
        assertEquals(3, found.get(0).instructions().size(), describe(found));
    }

    @Test
    void withoutSamplesReportsEveryRegionWithASlowInstruction() {
        Listing divide = Architecture.AARCH64.load("slow-divide.tsv");
        List<SlowInstructions> findings = new SlowInstructionRule(costs("apple-m2"))
                .apply(divide.code(), Architecture.AARCH64.registers);
        // The main loop, and the pre- and post-loops, each with a divide.
        assertTrue(findings.size() >= 2, describe(findings));
        assertTrue(findings.stream().allMatch(found -> found.slowSamples() == 0));
    }

    // In an if/else chain each iteration runs one arm, and the bounds count that arm only:
    // the one whose mean latency times its samples plus one is highest. Over sorted data the
    // chain in the loop has its samples on the second and third tests and the last arm's sub.
    @Test
    void boundsFollowTheArmTaken() {
        Listing method = Architecture.AARCH64.load("if-else-sorted.tsv");
        ControlFlowGraph controlFlow = ControlFlowGraph.of(method.code());
        List<Instruction> code = controlFlow.instructions();
        InstructionCosts costs = costs("apple-m2");
        @SuppressWarnings("unchecked")
        Optional<InstructionCosts.Cost>[] cost = new Optional[code.size()];
        long[] samples = new long[code.size()];
        int sub = -1;
        for (int i = 0; i < code.size(); i++) {
            cost[i] = costs.of(code.get(i));
            samples[i] = method.count(code.get(i));
            if (code.get(i).address() == Listing.BASE + 0x104) {
                sub = i;
            }
        }
        int loop = controlFlow.innermostLoop(controlFlow.blockOf(sub));
        assertTrue(loop >= 0);
        BitSet path = SlowInstructionRule.takenPath(controlFlow, cost, samples, loop);
        BitSet body = new BitSet();
        BitSet blocks = controlFlow.loops().get(loop).blocks();
        for (int b = blocks.nextSetBit(0); b >= 0; b = blocks.nextSetBit(b + 1)) {
            body.set(controlFlow.blocks().get(b).start(), controlFlow.blocks().get(b).end());
        }
        BitSet outside = (BitSet) path.clone();
        outside.andNot(body);
        assertTrue(outside.isEmpty(), "path leaves the loop");
        Map<Long, Boolean> taken = new TreeMap<>();
        for (long offset : new long[] {0x0d0, 0x0dc, 0x0e4, 0x0f0, 0x0f8, 0x104, 0x108}) {
            int index = -1;
            for (int i = 0; i < code.size(); i++) {
                if (code.get(i).address() == Listing.BASE + offset) {
                    index = i;
                }
            }
            taken.put(offset, path.get(index));
        }
        // Into the sampled tests, past the cmp/b.lt to the sampled sub, then the join.
        assertEquals(Map.of(0x0d0L, false, 0x0dcL, true, 0x0e4L, false, 0x0f0L, true, 0x0f8L, false,
                0x104L, true, 0x108L, true), taken, taken.toString());
        assertTrue(path.cardinality() < body.cardinality());
    }
}
