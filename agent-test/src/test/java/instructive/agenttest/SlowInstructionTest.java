package instructive.agenttest;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import instructive.agent.InstructionProfile;
import instructive.agent.InstructionProfileFormatter;
import instructive.agent.Recorder;
import instructive.agent.Sampler;
import instructive.analyse.Microarchitecture;
import instructive.analyse.SlowInstructionRule;
import instructive.analyse.SlowInstructions;
import instructive.disassemble.Instruction;
import instructive.disassemble.RegisterModel;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Finds the division and square root in loops that spend their time on them, on the
 * microarchitecture the test runs on (identified from the recording environment), and
 * nothing in a loop of multiplies.
 *
 * <p>Where the microarchitecture is assumed rather than identified (x86-64 translated by
 * Rosetta 2 in Docker on Apple silicon), where in a hot loop samples land says nothing
 * about the core the costs describe: there, slow instructions in hot regions are reported
 * whatever their share of the samples.
 */
class SlowInstructionTest {
    private static final String ARCHITECTURE = System.getProperty("os.arch");
    private static final int N = 1 << 12;

    private static Microarchitecture microarchitecture;
    private static int[] values;
    private static int[] divisors;
    private static double[] doubles;

    @BeforeAll
    static void setUp() {
        assumeTrue(RegisterModel.forArchitecture(ARCHITECTURE).isPresent(), "no model for " + ARCHITECTURE);
        microarchitecture = Microarchitecture.of(Recorder.currentEnvironment()).orElseThrow();
        Random random = new Random(1);
        values = new int[N];
        divisors = new int[N];
        doubles = new double[N];
        for (int i = 0; i < N; i++) {
            values[i] = random.nextInt();
            divisors[i] = 1 + random.nextInt(1000);
            doubles[i] = random.nextDouble() * 1000;
        }
    }

    @AfterEach
    void stopSampler() {
        Sampler.stop();
    }

    @Test
    void findsDivisionInALoop() {
        Result result = profile("divide", () -> divide(values, divisors));
        expect(result, found -> found.inLoop()
                && found.instructions().stream().anyMatch(slow -> isDivision(slow.instruction()) && slow.lowThroughput()));
    }

    @Test
    void findsRemainderOnTheCarriedChain() {
        Result result = profile("remainderChain", () -> remainderChain(values, 1_000_003 + values.length));
        expect(result, found -> found.inLoop() && found.recurrenceLatency() >= SlowInstructionRule.MINIMUM_LATENCY
                && found.instructions().stream().anyMatch(slow -> isDivision(slow.instruction()) && slow.onRecurrence()));
    }

    @Test
    void findsSquareRootOnTheCarriedChain() {
        // On the chain, so it can't be vectorised: JDK 17 vectorises a sum of square roots
        // on AArch64, and LLVM's Apple model has no cost for a vector fsqrt.
        Result result = profile("sqrtChain", () -> (long) sqrtChain(doubles));
        expect(result, found -> found.inLoop() && found.instructions().stream()
                .anyMatch(slow -> slow.instruction().mnemonic().contains("sqrt") && slow.onRecurrence()));
    }

    @Test
    void findsRemaindersOutsideLoops() {
        // Out of line, in a method without a loop (one remainder alone isn't enough: on an M2
        // a call spends most of its samples on the entry barrier and the return). Each call
        // takes the last one's result, so its divisions' latency is exposed, as the rule
        // assumes outside loops: with independent calls a Neoverse N2 overlapped them, and
        // sampled 7 in a second in the method, none near the divisions (analyse's
        // slow-remainders-independent-neoverse-n2.tsv).
        Result result = profile("remainders", () -> {
            int hash = 0;
            for (int i = 0; i < N; i++) {
                hash = remainders(values[i] ^ hash, divisors[i], divisors[N - 1 - i], divisors[i ^ 1]);
            }
            return hash;
        });
        expect(result, found -> !found.inLoop()
                && found.instructions().stream().anyMatch(slow -> isDivision(slow.instruction())));
    }

    @Test
    void leavesMultipliesAlone() {
        // C2 vectorises it; x86's pmulld has a latency of 10 on Skylake, but no iteration
        // waits for another's, so its latency is never what's reported. Its throughput can
        // be: with AVX-512, LLVM's Sapphire Rapids model (Granite Rapids CI runners) has
        // vpmulld zmm at one per 2 cycles on port 0, the loop's bottleneck, which is found
        // (analyse's slow-multiply-avx512.tsv). (A sum of products isn't used: JDK 17 reduces
        // each x86 iteration's vectors with phaddd, one per 2 cycles on Skylake, also found.)
        int[] products = new int[N];
        Result result = profile("multiply", () -> multiply(values, divisors, products));
        for (SlowInstructions found : result.findings) {
            assertTrue(found.instructions().stream().allMatch(SlowInstructions.Slow::lowThroughput), result.report);
            assertTrue(found.unitCycles() >= found.recurrenceLatency(), result.report);
        }
    }

    static long divide(int[] a, int[] b) {
        int sum = 0;
        for (int i = 0; i < a.length; i++) {
            sum += a[i] / b[i];
        }
        return sum;
    }

    // Each iteration's remainder needs the last's: the division is on the carried chain.
    static long remainderChain(int[] a, int modulus) {
        int r = 1;
        for (int i = 0; i < a.length; i++) {
            r = (r * 31 + a[i]) % modulus;
        }
        return r;
    }

    static double sqrtChain(double[] a) {
        double x = 0;
        for (int i = 0; i < a.length; i++) {
            x = Math.sqrt(x + a[i]);
        }
        return x;
    }

    static int remainders(int hash, int a, int b, int c) {
        return ((hash % a) * 31 + hash) % b * 17 % c;
    }

    static long multiply(int[] a, int[] b, int[] c) {
        for (int i = 0; i < a.length; i++) {
            c[i] = a[i] * b[i];
        }
        return c[a.length - 1];
    }

    private static boolean isDivision(Instruction instruction) {
        String mnemonic = instruction.mnemonic();
        return mnemonic.endsWith("div");
    }

    // A finding matches: the hottest on an identified core; any where the core is assumed.
    private static void expect(Result result, Predicate<SlowInstructions> expected) {
        assertFalse(result.findings.isEmpty(), result.report);
        if (microarchitecture.assumed()) {
            assertTrue(result.findings.stream().anyMatch(expected), result.report);
        } else {
            assertTrue(expected.test(result.findings.get(0)), result.report);
        }
    }

    private record Result(InstructionProfile profile, List<SlowInstructions> findings, String report) {}

    // Profiles `kernel` for a second, after running it enough to compile it, and applies the
    // rule to the method named `name`.
    private static Result profile(String name, LongSupplier kernel) {
        long sink = 0;
        for (int i = 0; i < 5000; i++) {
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
        String method = "SlowInstructionTest." + name + "(";
        InstructionProfile[] hottest = new InstructionProfile[1];
        Sampler.forEachHottestMethod(Integer.MAX_VALUE, profile -> {
            if (hottest[0] == null && profile.name().contains(method)) {
                hottest[0] = profile.snapshot();
            }
        });
        assertNotNull(hottest[0], "no samples of " + name + " (" + sink + ")");
        InstructionProfile profile = hottest[0];
        List<Instruction> code = InstructionProfileFormatter.forArchitecture(ARCHITECTURE).orElseThrow()
                .decodeAll(profile.machineCode().orElseThrow(), profile.address());
        SlowInstructionRule rule = microarchitecture.assumed()
                ? new SlowInstructionRule(microarchitecture.costs(), SlowInstructionRule.DEFAULT_MINIMUM_REGION_SHARE, 0)
                : new SlowInstructionRule(microarchitecture.costs());
        List<SlowInstructions> findings = rule.apply(code, RegisterModel.forArchitecture(ARCHITECTURE).orElseThrow(),
                        instruction -> profile.count((int) (instruction.address() - profile.address())));
        writeListing(name, profile, code);
        return new Result(profile, findings, describe(profile, findings));
    }

    // With -Pinstructive.tsv, writes the method as an analyse test listing.
    private static void writeListing(String name, InstructionProfile profile, List<Instruction> code) {
        String directory = System.getProperty("instructive.tsv", "");
        if (directory.isEmpty()) {
            return;
        }
        StringBuilder listing = new StringBuilder("# SlowInstructionTest." + name + ": C2 on JDK "
                + Runtime.version().feature() + ", " + System.getProperty("os.name") + " " + ARCHITECTURE + ", "
                + microarchitecture.reason() + ", one second of samples. Columns: bytes, samples, offset and "
                + "disassembly.\n");
        byte[] bytes = profile.machineCode().orElseThrow();
        for (Instruction instruction : code) {
            int offset = (int) (instruction.address() - profile.address());
            StringBuilder hex = new StringBuilder();
            for (int i = 0; i < instruction.length(); i++) {
                hex.append(i == 0 ? "" : " ").append(String.format("%02x", bytes[offset + i]));
            }
            listing.append(hex).append('\t').append((int) profile.count(offset)).append('\t')
                    .append(String.format(Locale.ROOT, "+0x%03x  %s", offset, instruction.text())).append('\n');
        }
        try {
            Files.createDirectories(Path.of(directory));
            Files.writeString(Path.of(directory, "slow-" + name + ".tsv"), listing);
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    private static String describe(InstructionProfile profile, List<SlowInstructions> findings) {
        StringBuilder report = new StringBuilder(profile.name() + " L" + profile.compLevel() + ", " + profile.sampled()
                + " samples, " + microarchitecture.reason() + "\n");
        for (SlowInstructions found : findings) {
            report.append(String.format(Locale.ROOT, "  region %s: %d of %d samples slow; recurrence %d cycles, "
                            + "unit %s %.2f, dispatch %.2f%n",
                    found.inLoop() ? "+0x" + Long.toHexString(found.header() - profile.address()) : "outside loops",
                    found.slowSamples(), found.samples(), found.recurrenceLatency(), found.busiestUnit(),
                    found.unitCycles(), found.dispatchCycles()));
            for (SlowInstructions.Slow slow : found.instructions()) {
                report.append(String.format(Locale.ROOT, "    +0x%x %s: latency %d, reciprocal throughput %.2f%s, "
                                + "%d samples%n", slow.instruction().address() - profile.address(),
                        slow.instruction().text(), slow.latency(), slow.cost().reciprocalThroughput(),
                        slow.onRecurrence() ? ", on the carried cycle" : "", slow.samples()));
            }
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (PrintStream out = new PrintStream(bytes, true, StandardCharsets.UTF_8)) {
            new InstructionProfileFormatter().allInstructions().format(profile, out);
        }
        return report + bytes.toString(StandardCharsets.UTF_8);
    }
}
