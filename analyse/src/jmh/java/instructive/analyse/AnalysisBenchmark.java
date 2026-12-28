package instructive.analyse;

import instructive.analyse.report.Analysis;
import instructive.analyse.report.Hotspots;
import instructive.recording.MethodRecord;
import instructive.recording.Recording;
import instructive.recording.RecordingReader;
import java.io.IOException;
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
import org.openjdk.jmh.annotations.Warmup;

/**
 * {@link Analysis#analyse} (every rule and the inferred IPC) on methods of a recording
 * ({@code -Dinstructive.recording}, default {@code ../perf/javac.rec}), by rank in its
 * hotspots.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
@Fork(1)
@Warmup(iterations = 5, time = 2)
@Measurement(iterations = 5, time = 2)
public class AnalysisBenchmark {
    @Param({"1", "185", "202", "207"})
    public int rank;

    private Analysis analysis;
    private MethodRecord method;

    @Setup
    public void setup() throws IOException {
        Recording recording = RecordingReader.read(Path.of(System.getProperty("instructive.recording", "../perf/javac.rec")));
        method = Hotspots.of(recording).methods().get(rank - 1);
        analysis = Analysis.of(recording.environment());
    }

    @Benchmark
    public Analysis.MethodAnalysis analyse() {
        return analysis.analyse(method);
    }
}
