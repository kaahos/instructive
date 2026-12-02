package instructive.analyse;

import java.util.List;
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
 * {@link G1PostBarrierRule} on recorded listings. G1 post-barriers crossing regions, a self-assignment, and old-to-old stores that stay in their region.
 * {@code sampled} uses the listing's samples; {@code unsampled} has none, so every candidate is analysed.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Fork(1)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
public class G1PostBarrierBenchmark {
    @Param({
        "g1-old-to-young.tsv",
        "g1-self-assignment.tsv",
        "g1-old-to-old.tsv",
        "list-add.tsv",
        "x86/g1-old-to-young-jdk21.tsv",
        "x86/g1-self-assignment.tsv",
        "x86/g1-old-to-old.tsv",
        "x86/list-add.tsv"
    })
    public String listing;

    private RecordedListing method;
    private G1PostBarrierRule rule;

    @Setup
    public void setup() {
        method = RecordedListing.load(listing);
        rule = new G1PostBarrierRule(method.architecture().cardMarks);
    }

    @Benchmark
    public List<G1PostBarrierInLoop> sampled() {
        return rule.apply(method.code(), method.registers(), method::count);
    }

    @Benchmark
    public List<G1PostBarrierInLoop> unsampled() {
        return rule.apply(method.code(), method.registers());
    }
}
