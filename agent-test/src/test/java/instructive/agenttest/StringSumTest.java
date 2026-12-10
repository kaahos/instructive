package instructive.agenttest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import instructive.agent.InstructionProfileFormatter;
import instructive.analyse.AllocationInLoopRule;
import instructive.analyse.AllocationModel;
import instructive.analyse.BranchModel;
import instructive.analyse.CardMarkModel;
import instructive.analyse.CardMarkRule;
import instructive.analyse.CheckModel;
import instructive.analyse.FailedCheckRule;
import instructive.analyse.FetchInLoopRule;
import instructive.analyse.G1PostBarrierRule;
import instructive.analyse.InductionModel;
import instructive.analyse.InlineCacheModel;
import instructive.analyse.LongDependencyChainRule;
import instructive.analyse.MegamorphicCallRule;
import instructive.analyse.MemoryOrderingModel;
import instructive.analyse.MissedReductionVectorisationRule;
import instructive.analyse.MissedVectorisationRule;
import instructive.analyse.NotUnrolledLoopRule;
import instructive.analyse.PointerChasingRule;
import instructive.analyse.UnpredictableBranchRule;
import instructive.analyse.VectorisationModel;
import instructive.disassemble.Instruction;
import instructive.disassemble.RegisterModel;
import instructive.recording.MethodRecord;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.function.ToLongFunction;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link StringSum#testString()}, summing a string's chars, profiled on strings of
 * different lengths and analysed by every rule, through a recording written by the agent
 * and read back, as the offline tools would see it.
 *
 * <p>The code C2 emits for it depends on the whole JVM's history: {@code String.charAt}'s
 * profile is shared by every caller. If its UTF-16 branch has never been taken, C2 traps
 * there and unrolls the loop 16 times; if it has been taken now and then, C2 compiles it
 * as a call to {@code StringUTF16.charAt} ("low call site frequency"), and a call in the
 * loop stops it being unrolled, and makes it reload the string's fields and test its coder
 * on every iteration. The Gradle test JVM is the second kind. So each kind runs in a JVM of
 * its own ({@link StringSumMain}), and the test checks the rules tell the two apart.
 */
class StringSumTest {
    private static final String ARCHITECTURE = System.getProperty("os.arch");
    private static final int[] LENGTHS = {1, 16, 256, 4096, 65536, 1 << 20};

    // Rules that have nothing to find in this loop: no stores, atomics, allocation,
    // inline caches or pointers followed.
    private static final List<String> NOTHING_TO_FIND = List.of("PointerChasingRule", "MegamorphicCallRule",
            "MissedVectorisationRule", "FetchInLoopRule", "AllocationInLoopRule", "CardMarkRule", "G1PostBarrierRule");

    @TempDir
    Path directory;

    @BeforeAll
    static void onlyOnASupportedArchitecture() {
        assumeTrue(InductionModel.forArchitecture(ARCHITECTURE).isPresent(), "no models for " + ARCHITECTURE);
    }

    /**
     * Only Latin-1 strings have reached {@code String.charAt}: C2 unrolls the loop (16
     * times on AArch64, 8 or 16 on x86-64), but keeps one accumulator, so each iteration
     * is a serial chain of adds carried round the loop: a recurrence. Short strings never
     * reach the unrolled loop, so the scalar loop before it may be reported as not unrolled.
     */
    @Test
    void latin1Only() throws Exception {
        Map<Integer, Map<String, Integer>> findings = run("latin1", "string");
        for (int length : LENGTHS) {
            nothingToFind(findings, length);
            assertEquals(0, findings.get(length).get("FailedCheckRule"), length + " chars: no trap in the loop");
            assertEquals(0, findings.get(length).get("UnpredictableBranchRule"), length + " chars");
        }
        for (int length : new int[] {4096, 65536, 1 << 20}) {
            assertEquals(0, findings.get(length).get("NotUnrolledLoopRule"), length + " chars: unrolled");
            assertEquals(1, findings.get(length).get("LongDependencyChainRule"), length + " chars: the sum's chain");
            assertEquals(1, findings.get(length).get("MissedReductionVectorisationRule"),
                    length + " chars: the sum, unrolled but scalar");
        }
    }

    /**
     * {@code String.charAt} has seen a few UTF-16 strings: the loop keeps a call, isn't
     * unrolled, and so has no long chain. It also keeps the range check, as a trap, and the
     * coder test, which {@code FailedCheckRule} and {@code UnpredictableBranchRule} report on
     * some lengths, JDKs and architectures, though no check fails and both branches always
     * go the same way: samples land on the loads after them. They aren't asserted.
     */
    @Test
    void utf16SeenElsewhere() throws Exception {
        Map<Integer, Map<String, Integer>> findings = run("utf16", "string");
        for (int length : LENGTHS) {
            nothingToFind(findings, length);
            assertEquals(0, findings.get(length).get("LongDependencyChainRule"), length + " chars: not unrolled");
            assertEquals(0, findings.get(length).get("MissedReductionVectorisationRule"), length + " chars: not unrolled");
        }
        for (int length : new int[] {4096, 65536, 1 << 20}) {
            assertEquals(1, findings.get(length).get("NotUnrolledLoopRule"), length + " chars: not unrolled");
        }
    }

    /** {@code StringBuilder.charAt} has seen only Latin-1 strings: unrolled, like a string's. */
    @Test
    void builderLatin1Only() throws Exception {
        Map<Integer, Map<String, Integer>> findings = run("latin1", "builder");
        for (int length : LENGTHS) {
            nothingToFind(findings, length);
        }
        for (int length : new int[] {4096, 65536, 1 << 20}) {
            assertEquals(0, findings.get(length).get("NotUnrolledLoopRule"), length + " chars: unrolled");
            assertEquals(1, findings.get(length).get("MissedReductionVectorisationRule"), length + " chars");
        }
    }

    /**
     * {@code StringBuilder.charAt} has seen UTF-16 strings. From JDK 21 it reads a UTF-16
     * char with the {@code StringUTF16.getChar} intrinsic, which is never a call, so the
     * loop stays free of calls: C2 tests the coder once, before the loop, and unrolls a
     * copy of it for each coder (loop unswitching). Only the Latin-1 copy runs, so only it
     * is hot enough to report. On JDK 17 it calls {@code StringUTF16.charAt}, as
     * {@code String.charAt} does, and the loop isn't unrolled.
     */
    @Test
    void builderUtf16SeenElsewhere() throws Exception {
        Map<Integer, Map<String, Integer>> findings = run("utf16", "builder");
        boolean unswitched = Runtime.version().feature() >= 21;
        for (int length : LENGTHS) {
            nothingToFind(findings, length);
        }
        for (int length : new int[] {4096, 65536, 1 << 20}) {
            assertEquals(unswitched ? 0 : 1, findings.get(length).get("NotUnrolledLoopRule"), length + " chars");
            assertEquals(unswitched ? 1 : 0, findings.get(length).get("MissedReductionVectorisationRule"),
                    length + " chars");
        }
    }

    private static void nothingToFind(Map<Integer, Map<String, Integer>> findings, int length) {
        for (String rule : NOTHING_TO_FIND) {
            assertEquals(0, findings.get(length).get(rule), () -> length + " chars: " + rule);
        }
    }

    // Runs StringSumMain in a JVM of its own and returns, by length, each rule's number of
    // findings.
    private Map<Integer, Map<String, Integer>> run(String kind, String target)
            throws IOException, InterruptedException {
        List<String> command = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "--enable-native-access=ALL-UNNAMED",
                "-XX:CompileCommand=quiet",
                "-XX:CompileCommand=dontinline,instructive.agenttest.StringSum::testString*",
                "-Dinstructive.listing=" + Boolean.getBoolean("instructive.listing"),
                "-Dinstructive.tsv=" + System.getProperty("instructive.tsv", ""),
                "-cp",
                System.getProperty("java.class.path"),
                StringSumMain.class.getName(),
                kind,
                target,
                directory.toString()));
        for (int length : LENGTHS) {
            command.add(Integer.toString(length));
        }
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(process.waitFor(5, TimeUnit.MINUTES), "timed out: " + output);
        System.out.println(output);
        assertEquals(0, process.exitValue(), output);
        assertTrue(output.contains("OK"), output);

        Map<Integer, Map<String, Integer>> findings = new TreeMap<>();
        for (String line : output.split("\n")) {
            String[] fields = line.trim().split(" ");
            if (fields[0].equals("RULE")) {
                findings.computeIfAbsent(Integer.parseInt(fields[1]), length -> new LinkedHashMap<>())
                        .put(fields[2], Integer.parseInt(fields[3]));
            } else if (fields[0].equals("METHOD")) {
                assertTrue(Long.parseLong(fields[2]) > 0, () -> "no samples in testString: " + line);
                assertTrue(Integer.parseInt(fields[4]) > 0, () -> "no code recorded: " + line);
            }
        }
        assertEquals(LENGTHS.length, findings.size(), output);
        return findings;
    }

    // Every rule, by name, with its findings on the recorded method.
    static Map<String, List<?>> applyEveryRule(MethodRecord method) {
        List<Instruction> code = InstructionProfileFormatter.forArchitecture(ARCHITECTURE).orElseThrow()
                .decodeAll(method.code(), method.codeBegin());
        RegisterModel registers = RegisterModel.forArchitecture(ARCHITECTURE).orElseThrow();
        ToLongFunction<Instruction> samples =
                instruction -> method.countAt((int) (instruction.address() - method.codeBegin()));
        Map<String, List<?>> findings = new LinkedHashMap<>();
        findings.put("LongDependencyChainRule", new LongDependencyChainRule().apply(code, registers, samples));
        findings.put("NotUnrolledLoopRule",
                new NotUnrolledLoopRule(InductionModel.forArchitecture(ARCHITECTURE).orElseThrow())
                        .apply(code, registers, samples));
        findings.put("PointerChasingRule", new PointerChasingRule().apply(code, registers, samples));
        findings.put("FailedCheckRule",
                new FailedCheckRule(CheckModel.forArchitecture(ARCHITECTURE).orElseThrow())
                        .apply(code, registers, samples));
        findings.put("UnpredictableBranchRule",
                new UnpredictableBranchRule(BranchModel.forArchitecture(ARCHITECTURE).orElseThrow())
                        .apply(code, registers, samples));
        findings.put("MegamorphicCallRule",
                new MegamorphicCallRule(InlineCacheModel.forArchitecture(ARCHITECTURE).orElseThrow())
                        .apply(code, samples));
        findings.put("MissedVectorisationRule",
                new MissedVectorisationRule(VectorisationModel.forArchitecture(ARCHITECTURE).orElseThrow())
                        .apply(code, registers, samples));
        findings.put("MissedReductionVectorisationRule",
                new MissedReductionVectorisationRule(VectorisationModel.forArchitecture(ARCHITECTURE).orElseThrow())
                        .apply(code, registers, samples));
        findings.put("FetchInLoopRule",
                new FetchInLoopRule(MemoryOrderingModel.forArchitecture(ARCHITECTURE).orElseThrow())
                        .apply(code, samples));
        findings.put("AllocationInLoopRule",
                new AllocationInLoopRule(AllocationModel.forArchitecture(ARCHITECTURE).orElseThrow())
                        .apply(code, registers, samples));
        findings.put("CardMarkRule",
                new CardMarkRule(CardMarkModel.forArchitecture(ARCHITECTURE).orElseThrow())
                        .apply(code, registers, samples));
        findings.put("G1PostBarrierRule",
                new G1PostBarrierRule(CardMarkModel.forArchitecture(ARCHITECTURE).orElseThrow())
                        .apply(code, registers, samples));
        return findings;
    }
}
