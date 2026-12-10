package instructive.agenttest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import instructive.agent.InstructionProfile;
import instructive.agent.InstructionProfileFormatter;
import instructive.agent.Sampler;
import instructive.analyse.CardMarkInLoop;
import instructive.analyse.CardMarkModel;
import instructive.analyse.CardMarkRule;
import instructive.disassemble.Disassembler;
import instructive.disassemble.Instruction;
import instructive.disassemble.RegisterModel;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Finds the Serial and Parallel collectors' card-marking store barrier: two threads store
 * references into unrelated slices of one array, 1 KiB apart, so on different cache lines
 * of the heap but with their cards on the same cache line of the card table. Run by the
 * {@code parallelGcTest} task ({@code -XX:+UseParallelGC}), where every store dirties its
 * card, and by {@code condCardMarkTest} ({@code -XX:+UseSerialGC -XX:+UseCondCardMark}),
 * where a card is checked first. Whether sharing a line of the card table makes the
 * stores slower depends on the machine: 3.5 times in Docker on an Apple M2, not at all on
 * GitHub Actions runners or macOS with two threads, so it isn't asserted.
 */
@Tag("card-mark")
class CardMarkTest {

    private static final String ARCHITECTURE = System.getProperty("os.arch");
    private static final int SLICE = 8;
    private static final int STORES = 1 << 16;
    // Slices 1 KiB apart: their cards are 2 bytes apart in the card table.
    private static final int NEAR = 1024 / 4;
    private static final boolean CONDITIONAL =
            ManagementFactory.getRuntimeMXBean().getInputArguments().contains("-XX:+UseCondCardMark");

    @BeforeAll
    static void onlyWithACardMarkingCollector() {
        assumeTrue(CardMarkModel.forArchitecture(ARCHITECTURE).isPresent(), "no model for " + ARCHITECTURE);
        List<String> arguments = ManagementFactory.getRuntimeMXBean().getInputArguments();
        assumeTrue(arguments.contains("-XX:+UseParallelGC") || arguments.contains("-XX:+UseSerialGC"),
                "needs the Serial or Parallel collector");
    }

    @AfterEach
    void stopSampler() {
        Sampler.stop();
    }

    @Test
    void findsTheCardMarkOfTwoThreadsStoringNearEachOther() throws Exception {
        Object[] values = new Object[16];
        for (int i = 0; i < values.length; i++) {
            values[i] = new Object();
        }
        Object[] array = new Object[NEAR * 2 + SLICE];
        for (int i = 0; i < 2_000; i++) {
            store(array, 0, values, STORES); // compile it
        }
        double near = run(array, values, NEAR);
        InstructionProfile profile = hottest("store");
        List<CardMarkInLoop> findings = apply(profile);
        String report = String.format("%.3f ns a store with the slices 1 KiB apart%n", near) + describe(profile, findings);
        assertFalse(findings.isEmpty(), report);
        CardMarkInLoop loop = findings.get(0);
        assertTrue(loop.samples() * 4 >= profile.sampled() * 3, report);
        assertFalse(loop.marks().isEmpty(), report);
        for (CardMarkInLoop.CardMark mark : loop.marks()) {
            assertEquals(CONDITIONAL, mark.conditional(), report);
        }
    }

    @Test
    void leavesStoresOfIntsAlone() throws Exception {
        int[] values = new int[16];
        int[] array = new int[NEAR * 2 + SLICE];
        for (int i = 0; i < 2_000; i++) {
            storeInts(array, 0, values, STORES);
        }
        Sampler.resetCounts();
        assertTrue(Sampler.start());
        try {
            inThreads(2, id -> storeInts(array, id * NEAR, values, STORES));
        } finally {
            Sampler.stop();
        }
        InstructionProfile profile = hottest("storeInts");
        List<CardMarkInLoop> findings = apply(profile);
        assertEquals(List.of(), findings, describe(profile, findings));
    }

    // Stores references into one slice of a shared array.
    static long store(Object[] array, int offset, Object[] values, int n) {
        for (int i = 0; i < n; i++) {
            array[offset + (i & (SLICE - 1))] = values[i & 15];
        }
        return array.length;
    }

    static long storeInts(int[] array, int offset, int[] values, int n) {
        for (int i = 0; i < n; i++) {
            array[offset + (i & (SLICE - 1))] = values[i & 15];
        }
        return array.length;
    }

    // Runs two threads storing into slices `stride` elements apart for a second, sampling,
    // and returns the nanoseconds a store took on each thread.
    private static double run(Object[] array, Object[] values, int stride) throws Exception {
        Sampler.resetCounts();
        assertTrue(Sampler.start());
        try {
            long stores = inThreads(2, id -> store(array, id * stride, values, STORES));
            return 2 * 1e9 / stores;
        } finally {
            Sampler.stop();
        }
    }

    private interface Kernel {
        long run(int thread);
    }

    // Runs `kernel` on `threads` threads for a second; returns the stores they made in all.
    private static long inThreads(int threads, Kernel kernel) throws Exception {
        CyclicBarrier start = new CyclicBarrier(threads);
        long[] stores = new long[threads];
        Thread[] workers = new Thread[threads];
        for (int t = 0; t < threads; t++) {
            int id = t;
            workers[t] = new Thread(() -> {
                try {
                    start.await();
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
                long deadline = System.nanoTime() + 1_000_000_000L;
                long count = 0;
                long sink = 0;
                while (System.nanoTime() < deadline) {
                    sink += kernel.run(id);
                    count += STORES;
                }
                stores[id] = count + (sink == 42 ? 1 : 0);
            });
            workers[t].start();
        }
        long total = 0;
        for (int t = 0; t < threads; t++) {
            workers[t].join();
            total += stores[t];
        }
        return total;
    }

    private static InstructionProfile hottest(String name) {
        String method = "CardMarkTest." + name + "(";
        InstructionProfile[] hottest = new InstructionProfile[1];
        Sampler.forEachHottestMethod(Integer.MAX_VALUE, profile -> {
            if (hottest[0] == null && profile.name().contains(method)) {
                hottest[0] = profile.snapshot();
            }
        });
        assertNotNull(hottest[0], "no samples of " + name);
        return hottest[0];
    }

    private static List<CardMarkInLoop> apply(InstructionProfile profile) {
        Disassembler disassembler = InstructionProfileFormatter.forArchitecture(ARCHITECTURE).orElseThrow();
        List<Instruction> code = disassembler.decodeAll(profile.machineCode().orElseThrow(), profile.address());
        return new CardMarkRule(CardMarkModel.forArchitecture(ARCHITECTURE).orElseThrow())
                .apply(code, RegisterModel.forArchitecture(ARCHITECTURE).orElseThrow(),
                        instruction -> profile.count((int) (instruction.address() - profile.address())));
    }

    private static String describe(InstructionProfile profile, List<CardMarkInLoop> findings) {
        StringBuilder report = new StringBuilder(profile.name() + " L" + profile.compLevel() + ", " + profile.sampled() + " samples\n");
        for (CardMarkInLoop loop : findings) {
            report.append(String.format("  loop at +0x%x: %d samples, %d on barriers: %s%n", loop.header() - profile.address(),
                    loop.samples(), loop.barrierSamples(), loop.marks().stream()
                            .map(mark -> (mark.conditional() ? "conditional " : "") + mark.dirty().text())
                            .collect(Collectors.joining("; "))));
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (PrintStream out = new PrintStream(bytes, true, StandardCharsets.UTF_8)) {
            new InstructionProfileFormatter().allInstructions().format(profile, out);
        }
        return report + bytes.toString(StandardCharsets.UTF_8);
    }
}
