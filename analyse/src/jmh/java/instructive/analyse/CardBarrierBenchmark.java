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
import java.util.concurrent.TimeUnit;
import java.util.function.ToLongFunction;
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
 * {@link CardMarkRule} and {@link G1PostBarrierRule} on large methods of a recording
 * ({@code -Dinstructive.recording}, default {@code ../perf/javac.rec}) by rank in its
 * hotspots, on graphs built once, as {@link Analysis} shares them between rules.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
@Fork(1)
@Warmup(iterations = 5, time = 2)
@Measurement(iterations = 5, time = 2)
public class CardBarrierBenchmark {
    @Param({"1", "185", "202", "207"})
    public int rank;

    private MethodGraphs graphs;
    private CardMarkModel cardMarks;
    private ToLongFunction<Instruction> samples;

    @Setup
    public void setup() throws IOException {
        Recording recording = RecordingReader.read(Path.of(System.getProperty("instructive.recording", "../perf/javac.rec")));
        MethodRecord method = Hotspots.of(recording).methods().get(rank - 1);
        Analysis analysis = Analysis.of(recording.environment());
        long base = method.codeBegin();
        List<Instruction> code = Disassembler.forArchitecture(recording.environment().osArch()).orElseThrow()
                .decodeAll(method.code(), base);
        graphs = MethodGraphs.of(code, analysis.registers());
        graphs.dependencies();
        cardMarks = CardMarkModel.forArchitecture(recording.environment().osArch()).orElseThrow();
        samples = instruction -> method.countAt((int) (instruction.address() - base));
    }

    @Benchmark
    public int barriers() {
        return new CardMarkRule(cardMarks).apply(graphs, samples).size()
                + new G1PostBarrierRule(cardMarks).apply(graphs, samples).size();
    }
}
