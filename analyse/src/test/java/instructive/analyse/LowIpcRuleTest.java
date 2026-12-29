package instructive.analyse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import instructive.disassemble.Instruction;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * The inferred IPC is a range over the Gantt chart's paths the samples say are taken: each
 * path's instructions over the cycles an iteration takes with iterations overlapped and
 * branches holding nothing up: the bound of
 * the loop's carried cycle, its busiest kind of instruction or its dispatch, on the costs of
 * {@code neoverse-n1} (AArch64) and {@code skylake} (x86-64) unless a test says otherwise.
 */
class LowIpcRuleTest {

    private static InstructionCosts costs(Architecture architecture) {
        return InstructionCosts.forCpu(architecture == Architecture.AARCH64 ? "neoverse-n1" : "skylake").orElseThrow();
    }

    private static InferredIpc infer(Architecture architecture, Listing code) {
        return infer(architecture, code, costs(architecture));
    }

    private static InferredIpc infer(Architecture architecture, Listing code, InstructionCosts costs) {
        return new LowIpcRule(costs, architecture.branches).infer(code.code(), architecture.registers, code::count)
                .orElseThrow();
    }

    // The schedule gantt draws by default.
    private static IssueSchedule schedule(Architecture architecture, Listing code) {
        long[] samples = code.code().stream().mapToLong(code::count).toArray();
        return IssueSchedule.ofHottestRegion(ControlFlowGraph.of(code.code()), architecture.registers,
                architecture.branches, costs(architecture), samples);
    }

    static Stream<Arguments> listings() throws IOException {
        List<Arguments> listings = new ArrayList<>();
        for (Architecture architecture : Architecture.values()) {
            Path directory = Path.of("src/test/resources/instructive/analyse/" + architecture.directory);
            try (Stream<Path> files = Files.list(directory)) {
                files.map(file -> file.getFileName().toString()).filter(name -> name.endsWith(".tsv")).sorted()
                        .forEach(name -> listings.add(Arguments.of(architecture, name)));
            }
        }
        return listings.stream();
    }

    // Every taken path: each instruction once, overlapping iterations never slower than the
    // chart's lone iteration, nothing faster than its micro-ops dispatch, and none through a
    // greyed arm.
    @ParameterizedTest
    @MethodSource("listings")
    void eachTakenPathLiesBetweenDispatchAndItsChartsWidth(Architecture architecture, String listing) {
        Listing code = architecture.load(listing);
        IssueSchedule schedule = schedule(architecture, code);
        InferredIpc ipc = infer(architecture, code);
        assertEquals(schedule.paths(), ipc.paths());
        for (InferredIpc.Path path : ipc.taken()) {
            List<Integer> pathRows = java.util.Arrays.stream(path.rows()).boxed().toList();
            assertWholeBlocksLinked(schedule, pathRows);
            List<IssueSchedule.Row> rows = pathRows.stream().map(schedule.rows()::get).toList();
            assertEquals(rows.stream().map(IssueSchedule.Row::instruction).distinct().count(), path.instructions());
            assertTrue(rows.stream().noneMatch(IssueSchedule.Row::greyed), listing);
            assertEquals(IssueSchedule.width(rows), path.chartCycles());
            assertEquals(rows.stream().mapToLong(IssueSchedule.Row::samples).sum(), path.samples());
            int microOps = rows.stream().mapToInt(row -> Math.max(1,
                    row.cost().map(InstructionCosts.Cost::microOps).orElse(1))).sum();
            assertTrue(path.cycles() >= (double) microOps / ipc.dispatchWidth() - 1e-9, () -> path.cycles() + " cycles");
            // The chart times each join from its hottest way in: a path that takes it is timed
            // as drawn, so overlapping its iterations can only shorten it.
            boolean asDrawn = true;
            for (int i = 1; i < path.rows().length; i++) {
                asDrawn &= schedule.rows().get(path.rows()[i]).previous() == path.rows()[i - 1];
            }
            if (asDrawn) {
                assertTrue(path.cycles() <= path.chartCycles(), () -> path.cycles() + " > " + path.chartCycles());
            }
            // Only a loop's iterations overlap.
            assertTrue(ipc.inLoop() || !path.overlapped());
        }
        assertTrue(ipc.minimumIpc() <= ipc.hottest().ipc() && ipc.hottest().ipc() <= ipc.maximumIpc());
    }

    // hashCode's carried cycle is lsl, sub and add per element, 8 elements: 24 cycles of 1,
    // where the chart, starting with the loads and ending with the loop control, is 31 wide.
    @Test
    void aRecurrenceBoundsALoop() {
        InferredIpc ipc = infer(Architecture.AARCH64, Architecture.AARCH64.load("hash-code.tsv"));
        assertTrue(ipc.overlapped());
        InferredIpc.Path path = ipc.hottest();
        assertEquals(36, path.instructions());
        assertEquals(24.0, path.cycles(), 1e-9);
        assertEquals(31, path.chartCycles());
        assertEquals(1.5, ipc.minimumIpc(), 1e-9);
        assertEquals(1.5, ipc.maximumIpc(), 1e-9);
    }

    // A linked list: the next node and its item are two dependent 4-cycle loads.
    @Test
    void aPointerChaseBoundsALoop() {
        InferredIpc ipc = infer(Architecture.AARCH64, Architecture.AARCH64.load("linked-list-sum.tsv"));
        assertEquals(8.0, ipc.hottest().cycles(), 1e-9);
    }

    // The M2's model takes an sdiv every 10 cycles, and the loop has 4.
    @Test
    void aBusyUnitBoundsALoop() {
        InferredIpc ipc = infer(Architecture.AARCH64, Architecture.AARCH64.load("slow-divide.tsv"),
                InstructionCosts.forCpu("apple-m2").orElseThrow());
        assertEquals(40.0, ipc.hottest().cycles(), 1e-9);
    }

    // Unrolled independent stores: 65 single micro-op instructions, 6 a cycle.
    @Test
    void dispatchBoundsALoop() {
        InferredIpc ipc = infer(Architecture.X86, Architecture.X86.load("store-ints.tsv"));
        assertEquals(65, ipc.hottest().instructions());
        assertEquals(65.0 / 6, ipc.hottest().cycles(), 1e-9);
        assertEquals(6.0, ipc.maximumIpc(), 1e-9);
    }

    @ParameterizedTest
    @CsvSource({"AARCH64, hash-code.tsv", "X86, hash-code.tsv", "AARCH64, slow-sqrt-chain.tsv",
            "X86, store-ints.tsv", "AARCH64, linked-list-sum.tsv"})
    void aLoopWithoutBranchesIsOneIteration(Architecture architecture, String listing) {
        Listing code = architecture.load(listing);
        IssueSchedule schedule = schedule(architecture, code);
        InferredIpc ipc = infer(architecture, code);
        assertEquals(1, ipc.paths());
        assertEquals(1, ipc.taken().size());
        assertTrue(ipc.inLoop() && ipc.overlapped());
        assertEquals(schedule.rows().size(), ipc.hottest().instructions());
        assertEquals(IssueSchedule.width(schedule.rows()), ipc.hottest().chartCycles());
        // One iteration: each of the loop's instructions once.
        ControlFlowGraph.Loop loop = schedule.controlFlow().loops().get(schedule.loop());
        int instructions = 0;
        for (int b = loop.blocks().nextSetBit(0); b >= 0; b = loop.blocks().nextSetBit(b + 1)) {
            ControlFlowGraph.BasicBlock block = schedule.controlFlow().blocks().get(b);
            instructions += block.end() - block.start();
        }
        assertEquals(instructions, ipc.hottest().instructions());
        Instruction header = schedule.controlFlow().instructions()
                .get(schedule.controlFlow().blocks().get(loop.header()).start());
        assertEquals(header.address(), ipc.header());
    }

    // Random data takes every arm: a range over all 16 paths, each fewer instructions than
    // the loop (the chart repeats the code after a join in each arm; a path counts it once).
    @ParameterizedTest
    @CsvSource({"AARCH64, if-else-random.tsv, 16", "X86, if-else-random.tsv, 16", "AARCH64, switch-random.tsv, 4"})
    void aLoopWithSampledBranchesIsARange(Architecture architecture, String listing, int taken) {
        Listing code = architecture.load(listing);
        IssueSchedule schedule = schedule(architecture, code);
        InferredIpc ipc = infer(architecture, code);
        assertEquals(taken, ipc.taken().size());
        assertTrue(ipc.minimumIpc() < ipc.maximumIpc());
        assertTrue(ipc.overlapped());
        ControlFlowGraph.Loop loop = schedule.controlFlow().loops().get(schedule.loop());
        int instructions = 0;
        for (int b = loop.blocks().nextSetBit(0); b >= 0; b = loop.blocks().nextSetBit(b + 1)) {
            ControlFlowGraph.BasicBlock block = schedule.controlFlow().blocks().get(b);
            instructions += block.end() - block.start();
        }
        for (InferredIpc.Path path : ipc.taken()) {
            assertTrue(path.instructions() < instructions, path.instructions() + " of " + instructions);
        }
        long most = ipc.taken().stream().mapToLong(InferredIpc.Path::samples).max().orElseThrow();
        assertEquals(most, ipc.hottest().samples());
        // The region's samples are each instruction's once, not once per path.
        assertEquals(code.code().stream().mapToLong(code::count).sum(), ipc.samples());
    }

    // Sorted data takes one arm of each branch, so the arms without samples are greyed and
    // their paths left out: one path of 16 on AArch64.
    @Test
    void pathsThroughArmsNotTakenAreLeftOut() {
        Listing code = Architecture.AARCH64.load("if-else-sorted.tsv");
        IssueSchedule schedule = schedule(Architecture.AARCH64, code);
        InferredIpc ipc = infer(Architecture.AARCH64, code);
        assertEquals(16, ipc.paths());
        assertEquals(1, ipc.taken().size());
        assertEquals(ipc.minimumIpc(), ipc.maximumIpc());
        long greyed = schedule.pathRows(64).stream()
                .filter(path -> java.util.Arrays.stream(path).anyMatch(r -> schedule.rows().get(r).greyed())).count();
        assertEquals(15, greyed);
    }

    // A path is whole blocks from the region's first row, each entered by a link from the last.
    private static void assertWholeBlocksLinked(IssueSchedule schedule, List<Integer> path) {
        assertEquals(0, path.get(0));
        int r = 0;
        IssueSchedule.BlockSpan previous = null;
        while (r < path.size()) {
            int first = path.get(r);
            IssueSchedule.BlockSpan span = schedule.blockSpans().stream().filter(s -> s.firstRow() == first)
                    .findFirst().orElseThrow(() -> new AssertionError("row " + first + " starts no block"));
            for (int row = span.firstRow(); row <= span.lastRow(); row++, r++) {
                assertEquals(row, path.get(r));
            }
            if (previous != null) {
                assertTrue(schedule.links().contains(new IssueSchedule.Link(previous.lastRow(), span.firstRow())),
                        previous + " to " + span);
            }
            previous = span;
        }
    }

    // No sampled loop: one pass through the method, without the chart's loop control shift.
    @Test
    void withoutASampledLoopTheRegionIsTheMethod() {
        Listing code = Architecture.AARCH64.load("slow-remainders.tsv");
        InferredIpc ipc = infer(Architecture.AARCH64, code);
        assertFalse(ipc.inLoop());
        assertFalse(ipc.overlapped());
        assertEquals(code.code().get(0).address(), ipc.header());
        assertTrue(ipc.paths() > 1);
        for (InferredIpc.Path path : ipc.taken()) {
            assertEquals(Math.rint(path.cycles()), path.cycles());
        }
    }

    @Test
    void reportsBelowTheThreshold() {
        Architecture aarch64 = Architecture.AARCH64;
        // A chain of square roots: 28 instructions in 152 cycles.
        Listing chain = aarch64.load("slow-sqrt-chain.tsv");
        List<InferredIpc> found = new LowIpcRule(costs(aarch64), aarch64.branches).apply(chain.code(),
                aarch64.registers, chain::count);
        assertEquals(1, found.size());
        assertTrue(found.get(0).maximumIpc() < 0.5, () -> "IPC " + found.get(0).maximumIpc());
        // Independent stores issue 6 a cycle.
        Listing stores = Architecture.X86.load("store-ints.tsv");
        assertEquals(List.of(), new LowIpcRule(costs(Architecture.X86), Architecture.X86.branches)
                .apply(stores.code(), Architecture.X86.registers, stores::count));
        // The threshold is a parameter.
        Listing hash = aarch64.load("hash-code.tsv");
        double hashIpc = infer(aarch64, hash).maximumIpc();
        assertEquals(1, new LowIpcRule(costs(aarch64), aarch64.branches, hashIpc + 0.01)
                .apply(hash.code(), aarch64.registers, hash::count).size());
        assertEquals(0, new LowIpcRule(costs(aarch64), aarch64.branches, hashIpc)
                .apply(hash.code(), aarch64.registers, hash::count).size());
        // Reported only if every taken path is under the threshold: AArch64's two-way branch
        // on random data runs 1.57 to 1.71 a cycle, x86's 1.93 to 2.07.
        Listing twoWay = aarch64.load("if-else-two-way.tsv");
        assertEquals(1, new LowIpcRule(costs(aarch64), aarch64.branches)
                .apply(twoWay.code(), aarch64.registers, twoWay::count).size());
        Listing x86TwoWay = Architecture.X86.load("if-else-two-way.tsv");
        InferredIpc x86Range = infer(Architecture.X86, x86TwoWay);
        assertTrue(x86Range.minimumIpc() < 2 && x86Range.maximumIpc() >= 2, () -> x86Range.minimumIpc() + "-" + x86Range.maximumIpc());
        assertEquals(0, new LowIpcRule(costs(Architecture.X86), Architecture.X86.branches)
                .apply(x86TwoWay.code(), Architecture.X86.registers, x86TwoWay::count).size());
    }

    @Test
    void noCodeHasNoIpc() {
        assertTrue(new LowIpcRule(costs(Architecture.AARCH64), Architecture.AARCH64.branches)
                .infer(List.of(), Architecture.AARCH64.registers, instruction -> 0).isEmpty());
    }
}
