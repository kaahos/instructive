package instructive.analyse;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;

/**
 * The whole {@code gantt <recording> <rank> --method -o <file>} command (reading, analysis,
 * schedule, page) on methods of a recording ({@code -Dinstructive.recording}, default
 * {@code ../perf/javac.rec}), by rank in its hotspots.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
@Fork(1)
@Warmup(iterations = 5, time = 2)
@Measurement(iterations = 5, time = 2)
public class GanttBenchmark {
    @Param({"202", "207"})
    public int rank;

    private Method run;
    private String[] args;
    private Path output;
    private PrintStream sink;

    @Setup
    public void setup() throws Exception {
        // Main.run is package-private in instructive.analyse.report.
        run = Class.forName("instructive.analyse.report.Main")
                .getDeclaredMethod("run", String[].class, PrintStream.class, PrintStream.class);
        run.setAccessible(true);
        output = Files.createTempFile("gantt", ".html");
        args = new String[] {"gantt", System.getProperty("instructive.recording", "../perf/javac.rec"),
                Integer.toString(rank), "--method", "-o", output.toString()};
        sink = new PrintStream(new ByteArrayOutputStream());
    }

    @TearDown
    public void tearDown() throws IOException {
        Files.deleteIfExists(output);
    }

    @Benchmark
    public Object gantt() throws Exception {
        Object status = run.invoke(null, args, sink, sink);
        if (!Integer.valueOf(0).equals(status)) {
            throw new IllegalStateException("gantt exited with " + status);
        }
        return status;
    }
}
