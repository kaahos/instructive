package instructive.analyse;

import instructive.analyse.report.Analysis;
import instructive.analyse.report.Hotspots;
import instructive.disassemble.Disassembler;
import instructive.disassemble.Instruction;
import instructive.recording.MethodRecord;
import instructive.recording.Recording;
import instructive.recording.RecordingReader;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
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
 * {@link IssueSchedule#ofHottestRegion} and its inferred IPC on large methods of a recording
 * ({@code -Dinstructive.recording}, default {@code ../perf/javac.rec}), by rank in its
 * hotspots: the methods that dominate the analysis's time.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
@Fork(1)
@Warmup(iterations = 5, time = 2)
@Measurement(iterations = 5, time = 2)
public class IssueScheduleBenchmark {
    @Param({"1", "185", "202", "207"})
    public int rank;

    private MethodGraphs graphs;
    private BranchModel branches;
    private InstructionCosts costs;
    private long[] samples;

    @Setup
    public void setup() throws IOException {
        Recording recording = RecordingReader.read(Path.of(System.getProperty("instructive.recording", "../perf/javac.rec")));
        Hotspots hotspots = Hotspots.of(recording);
        MethodRecord method = hotspots.methods().get(rank - 1);
        Analysis analysis = Analysis.of(recording.environment());
        List<Instruction> code = Disassembler.forArchitecture(recording.environment().osArch()).orElseThrow()
                .decodeAll(method.code(), method.codeBegin());
        graphs = MethodGraphs.of(code, analysis.registers());
        branches = analysis.branches();
        costs = analysis.microarchitecture().costs();
        samples = Analysis.samples(method, code);
        graphs.memoryLocations();
    }

    @Benchmark
    public Optional<InferredIpc> hottestRegion() {
        return IssueSchedule.ofHottestRegion(graphs, branches, costs, samples).inferredIpc();
    }
}
