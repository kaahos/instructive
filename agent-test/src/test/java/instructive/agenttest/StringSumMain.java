package instructive.agenttest;

import instructive.agent.InstructionProfileFormatter;
import instructive.agent.Recorder;
import instructive.agent.Sampler;
import instructive.disassemble.Instruction;
import instructive.recording.MethodRecord;
import instructive.recording.RecordingReader;
import instructive.recording.Window;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.function.IntSupplier;

/**
 * Run in a JVM of its own by {@link StringSumTest}: profiles {@link StringSum#testString()}
 * or {@link StringSum#testStringBuilder()} at each length given, each in a copy of
 * {@link StringSum} of its own, records it, reads the recording back and applies every
 * rule ({@link StringSumTest#applyEveryRule}). Prints a {@code RULE <length> <rule>
 * <findings>} line per rule, a {@code METHOD} line per length, then the report, for the
 * test to parse.
 *
 * <p>Arguments: {@code latin1} or {@code utf16}, {@code string} or {@code builder}, a
 * directory for the recordings, the lengths. With {@code utf16}, {@code String.charAt} and
 * {@code StringBuilder.charAt} see a few UTF-16 strings first, as {@code String.charAt} had
 * in the test JVM: their UTF-16 branch has then been taken, rarely, so C2 neither inlines
 * {@code StringUTF16.charAt} ("low call site frequency") nor replaces it with a trap, and
 * the loop keeps a call. Without, the branch was never taken.
 */
public final class StringSumMain {
    public static void main(String[] args) throws Exception {
        boolean utf16 = args[0].equals("utf16");
        boolean builder = args[1].equals("builder");
        String target = "instructive.agenttest.StringSum." + (builder ? "testStringBuilder()I" : "testString()I");
        Path directory = Path.of(args[2]);
        if (utf16) {
            System.out.println("charAt saw UTF-16 strings: " + seeUtf16Now(Integer.getInteger("instructive.utf16Calls", 20_000)));
        }
        String architecture = System.getProperty("os.arch");
        for (int a = 3; a < args.length; a++) {
            int length = Integer.parseInt(args[a]);
            Window window = record(length, builder, directory.resolve(args[0] + "-" + args[1] + "-" + length + ".rec"));
            MethodRecord method = window.methods().stream()
                    .filter(m -> m.name().equals(target))
                    .max(Comparator.comparingLong(MethodRecord::count))
                    .orElseThrow(() -> new AssertionError("no " + target + " at " + length));
            System.out.println("METHOD " + length + " " + method.count() + " " + window.compiled() + " "
                    + (method.code() == null ? 0 : method.code().length));
            StringBuilder report = new StringBuilder("== " + args[0] + ", " + length + " chars: " + target + " L"
                    + method.compLevel() + ", " + method.codeSize() + " bytes, " + method.count() + " of "
                    + window.compiled() + " compiled samples\n");
            StringSumTest.applyEveryRule(method).forEach((rule, findings) -> {
                System.out.println("RULE " + length + " " + rule + " " + findings.size());
                report.append("  ").append(rule).append(": ").append(findings.size()).append('\n');
                for (Object finding : findings) {
                    String text = finding.toString();
                    report.append("    ").append(text, 0, Math.min(text.length(), 300)).append('\n');
                }
            });
            String tsv = System.getProperty("instructive.tsv", "");
            if (!tsv.isEmpty() && method.code() != null) {
                java.nio.file.Files.createDirectories(Path.of(tsv));
                writeListing(Path.of(tsv).resolve(args[1] + "-" + args[0] + "-" + length + ".tsv"), method, architecture,
                        args[1].equals("builder") ? "StringBuilder" : "String", args[0], length);
            }
            if (Boolean.getBoolean("instructive.listing") && method.code() != null) {
                List<Instruction> code = InstructionProfileFormatter.forArchitecture(architecture).orElseThrow()
                        .decodeAll(method.code(), method.codeBegin());
                for (Instruction instruction : code) {
                    int count = method.countAt((int) (instruction.address() - method.codeBegin()));
                    report.append(String.format("  %5s  %s%n", count == 0 ? "" : count, instruction));
                }
            }
            System.out.print(report);
        }
        System.out.println("OK");
    }

    // Writes `method` as an analyse test listing: bytes, samples, offset and disassembly.
    private static void writeListing(Path file, MethodRecord method, String architecture, String type, String kind,
            int length) throws java.io.IOException {
        StringBuilder listing = new StringBuilder();
        listing.append("# StringSum.test").append(type).append("()I: for (int i = 0, j = sequence.length(); i < j; ++i) "
                + "sum += sequence.charAt(i), over ").append(length).append(" Latin-1 chars in a ").append(type)
                .append(kind.equals("utf16") ? ", charAt having seen UTF-16 text" : ", charAt having seen only Latin-1")
                .append('\n');
        listing.append("# C2 on JDK ").append(Runtime.version().feature()).append(", ").append(System.getProperty("os.name"))
                .append(' ').append(architecture).append(", one second of samples. Columns: bytes, samples, offset and "
                        + "disassembly.\n");
        List<Instruction> code = InstructionProfileFormatter.forArchitecture(architecture).orElseThrow()
                .decodeAll(method.code(), method.codeBegin());
        for (Instruction instruction : code) {
            int offset = (int) (instruction.address() - method.codeBegin());
            StringBuilder bytes = new StringBuilder();
            for (int i = 0; i < instruction.length(); i++) {
                bytes.append(i == 0 ? "" : " ").append(String.format("%02x", method.code()[offset + i]));
            }
            listing.append(bytes).append('\t').append(method.countAt(offset)).append('\t')
                    .append(String.format("+0x%03x  %s %s", offset, instruction.mnemonic(), instruction.operands()).trim())
                    .append('\n');
        }
        java.nio.file.Files.writeString(file, listing);
    }

    // Calls String.charAt and StringBuilder.charAt `calls` times each, 1 in 100 on UTF-16
    // text, so their profiles have seen the UTF-16 branch taken, rarely: enough calls for
    // each to be profiled (a method is only profiled once it has run for a while, so a few
    // calls to a rarely used one, as StringBuilder.charAt is at startup, aren't recorded).
    private static int seeUtf16Now(int calls) {
        String latin1 = "ab";
        String utf16 = "日本";
        StringBuilder latin1Builder = new StringBuilder(latin1);
        StringBuilder utf16Builder = new StringBuilder(utf16);
        int sum = 0;
        for (int i = 0; i < calls; i++) {
            boolean rare = i % 100 == 0;
            sum += (rare ? utf16 : latin1).charAt(i & 1) + (rare ? utf16Builder : latin1Builder).charAt(i & 1);
        }
        return sum;
    }

    // Sums `length` chars, of a string or a builder, in a copy of StringSum of its own for a
    // second, and records the window to `file`.
    private static Window record(int length, boolean builder, Path file) throws Exception {
        StringBuilder chars = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            chars.append((char) ('a' + i % 26));
        }
        IntSupplier sum = copyOfStringSum(chars.toString(), builder);
        int sink = 0;
        // Long enough to compile it at C2: 20000 calls, or half a second of long strings.
        // The clock is read once per batch of calls summing about 64K chars: read once per
        // call, on a short string it took nearly all the time, in native code, leaving
        // testString too few samples to be recorded at all.
        int batch = Math.max(1, 65536 / length);
        long warm = System.nanoTime() + 500_000_000L;
        for (int i = 0; i < 20_000 || System.nanoTime() < warm; i += batch) {
            sink += sum(sum, batch);
        }
        Sampler.resetCounts();
        try (Recorder recorder = new Recorder(file)) {
            Sampler.start();
            try {
                long deadline = System.nanoTime() + 1_000_000_000L;
                while (System.nanoTime() < deadline) {
                    sink += sum(sum, batch);
                }
            } finally {
                Sampler.stop();
            }
            recorder.capture();
        }
        if (sink == 42) {
            System.out.println(sink);
        }
        return RecordingReader.read(file).windows().get(0);
    }

    // Calls `sum` `calls` times.
    private static int sum(IntSupplier sum, int calls) {
        int total = 0;
        for (int i = 0; i < calls; i++) {
            total += sum.getAsInt();
        }
        return total;
    }

    // A new StringSum class, defined from the same bytes by a loader of its own, so it is
    // compiled and profiled apart from every other copy.
    private static IntSupplier copyOfStringSum(String string, boolean builder) throws Exception {
        String name = StringSum.class.getName();
        byte[] bytes;
        try (InputStream in = StringSum.class.getResourceAsStream("StringSum.class")) {
            bytes = in.readAllBytes();
        }
        ClassLoader loader = new ClassLoader(StringSumMain.class.getClassLoader()) {
            @Override
            protected Class<?> loadClass(String className, boolean resolve) throws ClassNotFoundException {
                if (!className.equals(name)) {
                    return super.loadClass(className, resolve);
                }
                synchronized (getClassLoadingLock(className)) {
                    Class<?> loaded = findLoadedClass(className);
                    return loaded != null ? loaded : defineClass(className, bytes, 0, bytes.length);
                }
            }
        };
        return (IntSupplier) loader.loadClass(name).getConstructor(String.class, boolean.class)
                .newInstance(string, builder);
    }
}
