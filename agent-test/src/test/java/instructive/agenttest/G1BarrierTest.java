package instructive.agenttest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import instructive.agent.InstructionProfile;
import instructive.agent.InstructionProfileFormatter;
import instructive.agent.Sampler;
import instructive.analyse.CardMarkModel;
import instructive.analyse.G1PostBarrierInLoop;
import instructive.analyse.G1PostBarrierRule;
import instructive.disassemble.Disassembler;
import instructive.disassemble.Instruction;
import instructive.disassemble.RegisterModel;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Finds G1's post-barrier where it is expensive: references to young objects stored into
 * an array that survived a full GC, so every store crosses from an old region to a young
 * one and runs the barrier's slow path. Stores within a region, young to young or old to
 * old, run the same code but leave at its first check, and aren't reported. So does a
 * reference stored back into the field it was loaded from, old to young, unless it's
 * checked first (RoaringBitmap #294). Run by the
 * {@code g1BarrierTest} task ({@code -XX:+UseG1GC -Xmx128m}).
 */
@Tag("g1-barrier")
class G1BarrierTest {

    private static final String ARCHITECTURE = System.getProperty("os.arch");
    private static final int SIZE = 1024;
    private static final int STORES = 1 << 16;

    @BeforeAll
    static void onlyWithG1() {
        assumeTrue(CardMarkModel.forArchitecture(ARCHITECTURE).isPresent(), "no model for " + ARCHITECTURE);
        assumeTrue(ManagementFactory.getRuntimeMXBean().getInputArguments().contains("-XX:+UseG1GC"), "needs G1");
    }

    @AfterEach
    void stopSampler() {
        Sampler.stop();
    }

    @Test
    void findsTheBarrierOfStoresFromOldToYoung() {
        Object[] old = new Object[SIZE];
        System.gc(); // promotes the array to an old region
        InstructionProfile profile = profile(() -> old, G1BarrierTest::young);
        List<G1PostBarrierInLoop> findings = apply(new G1PostBarrierRule(model()), profile);
        String report = describe(profile, findings);
        assertFalse(findings.isEmpty(), report);
        G1PostBarrierInLoop loop = findings.get(0);
        assertTrue(loop.samples() * 4 >= profile.sampled() * 3, report);
        assertTrue(loop.barrierShare() >= G1PostBarrierRule.DEFAULT_MINIMUM_BARRIER_SHARE, report);
        assertEquals(1, loop.barriers().size(), report);
    }

    @Test
    void leavesStoresWithinYoungRegionsAlone() {
        assertBarrierButNotReported(profile(() -> new Object[SIZE], G1BarrierTest::young));
    }

    @Test
    void leavesStoresWithinOldRegionsAlone() {
        Object[] old = new Object[SIZE];
        Object[] values = young();
        System.gc(); // promotes both
        assertBarrierButNotReported(profile(() -> old, () -> values));
    }

    /**
     * {@code appender.container = appender.container.add(i)} with {@code add} returning
     * {@code this}: a field's value stored back into it. G1's barrier doesn't check whether
     * the value changed, so with the appender old and the container young every call pays
     * for the slow path (RoaringBitmap #294).
     */
    @Test
    void findsTheBarrierOfASelfAssignment() {
        Appender appender = new Appender();
        System.gc(); // promotes the appender
        appender.container = new Container();
        InstructionProfile profile = profile("selfAssigning", () -> selfAssigning(appender, STORES));
        List<G1PostBarrierInLoop> findings = apply(new G1PostBarrierRule(model()), profile);
        String report = describe(profile, findings);
        assertFalse(findings.isEmpty(), report);
        G1PostBarrierInLoop loop = findings.get(0);
        assertTrue(loop.barrierShare() >= G1PostBarrierRule.DEFAULT_MINIMUM_BARRIER_SHARE, report);
        assertEquals(1, loop.barriers().size(), report);
    }

    /**
     * The fix in RoaringBitmap #294: store the container only if {@code add} returned a
     * different one. It never does, so C2 compiles the store as an uncommon trap, and
     * there's no barrier left in the loop.
     */
    @Test
    void findsNoBarrierWhenTheSameReferenceIsntStoredAgain() {
        Appender appender = new Appender();
        System.gc();
        appender.container = new Container();
        InstructionProfile profile = profile("checked", () -> checked(appender, STORES));
        List<G1PostBarrierInLoop> findings = apply(new G1PostBarrierRule(model(), 0, 0), profile);
        assertEquals(List.of(), findings, describe(profile, findings));
    }

    static final class Container {
        final int[] values = new int[SIZE];
        int count;

        // Returns this: the container has room.
        Container add(int value) {
            values[count++ & (SIZE - 1)] = value;
            return this;
        }
    }

    static final class Appender {
        Container container = new Container();
    }

    static long selfAssigning(Appender appender, int n) {
        for (int i = 0; i < n; i++) {
            appender.container = appender.container.add(i);
        }
        return appender.container.count;
    }

    static long checked(Appender appender, int n) {
        for (int i = 0; i < n; i++) {
            Container container = appender.container.add(i);
            if (container != appender.container) {
                appender.container = container;
            }
        }
        return appender.container.count;
    }

    // The barrier is in the loop, but cheap: the stores don't cross regions.
    private static void assertBarrierButNotReported(InstructionProfile profile) {
        List<G1PostBarrierInLoop> all = apply(new G1PostBarrierRule(model(), 0, 0), profile);
        String report = describe(profile, all);
        assertFalse(all.isEmpty(), report);
        assertEquals(List.of(), apply(new G1PostBarrierRule(model()), profile), report);
    }

    static long store(Object[] array, Object[] values, int n) {
        for (int i = 0; i < n; i++) {
            array[i & (SIZE - 1)] = values[i & 15];
        }
        return array.length;
    }

    static Object[] young() {
        Object[] values = new Object[16];
        for (int i = 0; i < values.length; i++) {
            values[i] = new Object();
        }
        return values;
    }

    // Profiles `store` for a second, with an array and values from the suppliers on every
    // call, and returns its profile.
    private static InstructionProfile profile(Supplier<Object[]> arrays, Supplier<Object[]> values) {
        for (int i = 0; i < 2_000; i++) {
            store(new Object[SIZE], young(), STORES); // compile it
        }
        return profile("store", () -> store(arrays.get(), values.get(), STORES));
    }

    // Profiles `kernel` for a second, after running it enough to compile it, and returns the
    // profile of the method named `name`.
    private static InstructionProfile profile(String name, LongSupplier kernel) {
        long sink = 0;
        for (int i = 0; i < 2_000; i++) {
            sink += kernel.getAsLong();
        }
        Sampler.resetCounts();
        assertTrue(Sampler.start());
        try {
            long deadline = System.nanoTime() + 1_000_000_000L;
            while (System.nanoTime() < deadline) {
                sink += kernel.getAsLong();
            }
        } finally {
            Sampler.stop();
        }
        String method = "G1BarrierTest." + name + "(";
        InstructionProfile[] hottest = new InstructionProfile[1];
        Sampler.forEachHottestMethod(Integer.MAX_VALUE, profile -> {
            if (hottest[0] == null && profile.name().contains(method)) {
                hottest[0] = profile.snapshot();
            }
        });
        assertNotNull(hottest[0], "no samples of " + name + " (" + sink + ")");
        return hottest[0];
    }

    private static CardMarkModel model() {
        return CardMarkModel.forArchitecture(ARCHITECTURE).orElseThrow();
    }

    private static List<G1PostBarrierInLoop> apply(G1PostBarrierRule rule, InstructionProfile profile) {
        Disassembler disassembler = InstructionProfileFormatter.forArchitecture(ARCHITECTURE).orElseThrow();
        List<Instruction> code = disassembler.decodeAll(profile.machineCode().orElseThrow(), profile.address());
        return rule.apply(code, RegisterModel.forArchitecture(ARCHITECTURE).orElseThrow(),
                instruction -> profile.count((int) (instruction.address() - profile.address())));
    }

    private static String describe(InstructionProfile profile, List<G1PostBarrierInLoop> findings) {
        StringBuilder report = new StringBuilder(profile.name() + " L" + profile.compLevel() + ", " + profile.sampled() + " samples\n");
        for (G1PostBarrierInLoop loop : findings) {
            report.append(String.format("  loop at +0x%x: %d samples, %d (%.0f%%) on barriers: %s%n",
                    loop.header() - profile.address(), loop.samples(), loop.barrierSamples(), 100 * loop.barrierShare(),
                    loop.barriers().stream().map(barrier -> barrier.regionCheck().text()).collect(Collectors.joining("; "))));
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (PrintStream out = new PrintStream(bytes, true, StandardCharsets.UTF_8)) {
            new InstructionProfileFormatter().allInstructions().format(profile, out);
        }
        return report + bytes.toString(StandardCharsets.UTF_8);
    }
}
