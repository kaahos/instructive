package instructive.agenttest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import instructive.agent.InstructionProfile;
import instructive.agent.InstructionProfileFormatter;
import instructive.agent.Sampler;
import instructive.analyse.AllocationInLoop;
import instructive.analyse.AllocationInLoopRule;
import instructive.analyse.AllocationModel;
import instructive.disassemble.Disassembler;
import instructive.disassemble.Instruction;
import instructive.disassemble.RegisterModel;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.OptionalLong;
import java.util.SplittableRandom;
import java.util.function.ToLongFunction;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Finds loops that allocate on every iteration (autoboxing into an array or a list, a
 * small array per element, and a boxed sum before JDK 25), and leaves alone boxes from
 * Integer's cache, boxes escape analysis removes, and a primitive copy. Each is checked
 * against the bytes the thread allocated. Where escape analysis decides whether a loop
 * allocates, the rule has to agree with the bytes allocated, either way;
 * {@link EscapeAnalysisDisabledTest} runs those loops with it off, where they allocate.
 */
class AllocationInLoopTest {

    private static final String ARCHITECTURE = System.getProperty("os.arch");
    static final int LENGTH = 1 << 12;
    static final int KEY_BASE = 1000;

    @BeforeAll
    static void onlyOnASupportedArchitecture() {
        assumeTrue(AllocationModel.forArchitecture(ARCHITECTURE).isPresent(), "no model for " + ARCHITECTURE);
    }

    @AfterEach
    void stopSampler() {
        Sampler.stop();
    }

    @Test
    void findsIntegersBoxedIntoAnArray() {
        Integer[] out = new Integer[LENGTH];
        assertAllocates(profile("boxIntegers", data -> boxIntegers(data, out)), 16);
    }

    @Test
    void findsLongsBoxedIntoAnArray() {
        long[] values = new long[LENGTH];
        for (int i = 0; i < LENGTH; i++) {
            values[i] = 1000L + i;
        }
        Long[] out = new Long[LENGTH];
        assertAllocates(profile("boxLongs", data -> boxLongs(values, out)), 24);
    }

    @Test
    void findsIntegersBoxedIntoAList() {
        ArrayList<Integer> list = new ArrayList<>(LENGTH);
        assertAllocates(profile("addToList", data -> addToList(list, data)), 16);
    }

    @Test
    void findsAnArrayPerElement() {
        int[][] out = new int[LENGTH][];
        // int[2]: a 16-byte header with the length, and two ints.
        assertAllocates(profile("newPairs", data -> newPairs(data, out)), 24);
    }

    @Test
    void leavesCachedBoxesAlone() {
        Integer[] out = new Integer[LENGTH];
        assertDoesNotAllocate(profile("boxSmallIntegers", data -> boxSmallIntegers(data, out)));
    }

    /**
     * {@code Integer sum += data[i]}: a box per partial sum, unless escape analysis
     * removes them (JDK 25 does; JDK 17 and 21 don't). Whichever C2 did, the rule's
     * finding has to agree with what the thread allocated.
     * {@link EscapeAnalysisDisabledTest} checks the boxes are found when they're there.
     */
    @Test
    void findsBoxedPartialSumsIfEscapeAnalysisKeepsThem() {
        assertRuleAgreesWithAllocation(profile("sumBoxed", AllocationInLoopTest::sumBoxed), 16);
    }

    /**
     * {@code map.get(key)} with an {@code int} key: the key is boxed for the lookup. The
     * keys come from a random number generator, from 1,000 up so they're outside
     * {@code Integer}'s cache, and every one is in the map. Where C2 inlines the whole
     * lookup, escape analysis removes the box; where the box is passed to a call C2
     * doesn't inline, it is allocated. Which happens varies between JDKs, and between
     * machines with the same JDK build, so the rule's finding has to agree with what the
     * thread allocated. {@link EscapeAnalysisDisabledTest} checks the box is found when
     * it's there.
     */
    @Test
    void findsKeysBoxedForHashMapLookupsIfEscapeAnalysisKeepsThem() {
        HashMap<Integer, String> map = new HashMap<>();
        for (int key = KEY_BASE; key < KEY_BASE + LENGTH; key++) {
            map.put(key, Integer.toString(key));
        }
        SplittableRandom random = new SplittableRandom(42);
        assertRuleAgreesWithAllocation(profile("lookUpRandomKeys", data -> lookUpRandomKeys(map, random, data.length)), 16);
    }

    @Test
    void leavesAPrimitiveCopyAlone() {
        int[] out = new int[LENGTH];
        assertDoesNotAllocate(profile("copy", data -> copy(data, out)));
    }

    static long boxIntegers(int[] data, Integer[] out) {
        for (int i = 0; i < data.length; i++) {
            out[i] = data[i];
        }
        return out[out.length - 1];
    }

    static long lookUpRandomKeys(HashMap<Integer, String> map, SplittableRandom random, int count) {
        long length = 0;
        for (int i = 0; i < count; i++) {
            length += map.get(KEY_BASE + random.nextInt(LENGTH)).length();
        }
        return length;
    }

    static long boxSmallIntegers(int[] data, Integer[] out) {
        for (int i = 0; i < data.length; i++) {
            out[i] = data[i] & 127;
        }
        return out[out.length - 1];
    }

    static long boxLongs(long[] data, Long[] out) {
        for (int i = 0; i < data.length; i++) {
            out[i] = data[i];
        }
        return out[out.length - 1];
    }

    static long addToList(ArrayList<Integer> list, int[] data) {
        list.clear();
        for (int i = 0; i < data.length; i++) {
            list.add(data[i]);
        }
        return list.size();
    }

    static long newPairs(int[] data, int[][] out) {
        for (int i = 0; i < data.length; i++) {
            out[i] = new int[] {data[i], i};
        }
        return out[out.length - 1][0];
    }

    static long sumBoxed(int[] data) {
        Integer sum = 0;
        for (int i = 0; i < data.length; i++) {
            sum += data[i];
        }
        return sum;
    }

    static long copy(int[] data, int[] out) {
        for (int i = 0; i < data.length; i++) {
            out[i] = data[i];
        }
        return out[out.length - 1];
    }

    // The hottest finding is the loop the method spends its time in, and one of its
    // allocations is `size` bytes, initialised in the loop. The thread allocated that
    // much for every element, but for at most one per call: a boxed sum's last partial
    // sum is unboxed for the return, and never allocated.
    static void assertAllocates(Run run, long size) {
        InstructionProfile profile = run.profile();
        List<AllocationInLoop> findings = apply(profile);
        String report = run.describe(findings);
        assertFalse(findings.isEmpty(), report);
        AllocationInLoop loop = findings.get(0);
        assertTrue(loop.samples() * 10 >= profile.sampled() * 6, report);
        AllocationInLoop.Allocation allocation = loop.allocations().stream()
                .filter(candidate -> candidate.size().equals(OptionalLong.of(size)))
                .findFirst().orElse(null);
        assertNotNull(allocation, report);
        assertFalse(allocation.initialisation().isEmpty(), report);
        assertTrue(run.bytesPerElement() * LENGTH >= size * (LENGTH - 1), report);
    }

    // Where escape analysis decides whether a loop allocates: if the rule finds no
    // allocation, the thread allocated (next to) nothing; if it finds one, it is `size`
    // bytes and the thread allocated that much per element.
    private static void assertRuleAgreesWithAllocation(Run run, long size) {
        if (apply(run.profile()).isEmpty()) {
            assertTrue(run.bytesPerElement() < 1, run.describe(List.of()));
        } else {
            assertAllocates(run, size);
        }
    }

    // No finding, and the thread allocated (next to) nothing while running the loop.
    private static void assertDoesNotAllocate(Run run) {
        List<AllocationInLoop> findings = apply(run.profile());
        String report = run.describe(findings);
        assertEquals(List.of(), findings, report);
        assertTrue(run.bytesPerElement() < 1, report);
    }

    private static List<AllocationInLoop> apply(InstructionProfile profile) {
        Disassembler disassembler = InstructionProfileFormatter.forArchitecture(ARCHITECTURE).orElseThrow();
        List<Instruction> code = disassembler.decodeAll(profile.machineCode().orElseThrow(), profile.address());
        return new AllocationInLoopRule(AllocationModel.forArchitecture(ARCHITECTURE).orElseThrow())
                .apply(code, RegisterModel.forArchitecture(ARCHITECTURE).orElseThrow(),
                        instruction -> profile.count((int) (instruction.address() - profile.address())));
    }

    /**
     * A kernel's profile, and the bytes its thread allocated per element, measured with
     * {@code ThreadMXBean.getCurrentThreadAllocatedBytes()} over {@link #MEASURED_CALLS}
     * calls once it was compiled.
     */
    record Run(InstructionProfile profile, double bytesPerElement) {
        String describe(List<AllocationInLoop> findings) {
            return String.format("%.2f bytes allocated per element%n", bytesPerElement)
                    + AllocationInLoopTest.describe(profile, findings);
        }
    }

    private static final int MEASURED_CALLS = 200;

    // Profiles `kernel` for a second and returns the profile of the method named `name`,
    // with the bytes the thread allocates per element running it.
    static Run profile(String name, ToLongFunction<int[]> kernel) {
        int[] data = new int[LENGTH];
        for (int i = 0; i < LENGTH; i++) {
            data[i] = 1000 + i * 7; // outside Integer's cache
        }
        long sink = 0;
        for (int i = 0; i < 20_000; i++) {
            sink += kernel.applyAsLong(data); // compile it
        }
        com.sun.management.ThreadMXBean threads = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        assumeTrue(threads.isThreadAllocatedMemorySupported() && threads.isThreadAllocatedMemoryEnabled(),
                "per-thread allocation counting isn't available");
        long allocatedBefore = threads.getCurrentThreadAllocatedBytes();
        for (int i = 0; i < MEASURED_CALLS; i++) {
            sink += kernel.applyAsLong(data);
        }
        double bytesPerElement = (double) (threads.getCurrentThreadAllocatedBytes() - allocatedBefore) / MEASURED_CALLS / LENGTH;
        Sampler.resetCounts();
        assertTrue(Sampler.start());
        try {
            long deadline = System.nanoTime() + 1_000_000_000L;
            while (System.nanoTime() < deadline) {
                sink += kernel.applyAsLong(data);
            }
        } finally {
            Sampler.stop();
        }
        String method = "AllocationInLoopTest." + name + "(";
        InstructionProfile[] hottest = new InstructionProfile[1];
        Sampler.forEachHottestMethod(Integer.MAX_VALUE, profile -> {
            if (hottest[0] == null && profile.name().contains(method)) {
                hottest[0] = profile.snapshot();
            }
        });
        assertNotNull(hottest[0], "no samples of " + name + " (" + sink + ")");
        return new Run(hottest[0], bytesPerElement);
    }

    private static String describe(InstructionProfile profile, List<AllocationInLoop> findings) {
        StringBuilder report = new StringBuilder(profile.name() + " L" + profile.compLevel() + ", " + profile.sampled() + " samples\n");
        for (AllocationInLoop loop : findings) {
            report.append(String.format("  loop at +0x%x: %d samples, %d on allocations: %s%n", loop.header() - profile.address(),
                    loop.samples(), loop.allocationSamples(), loop.allocations().stream()
                            .map(allocation -> allocation.size() + " bytes at " + allocation.bump().text())
                            .collect(Collectors.joining("; "))));
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (PrintStream out = new PrintStream(bytes, true, StandardCharsets.UTF_8)) {
            new InstructionProfileFormatter().allInstructions().format(profile, out);
        }
        return report + bytes.toString(StandardCharsets.UTF_8);
    }
}
