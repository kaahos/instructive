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
 * {@link UnpredictableBranchRule} on recorded listings. A switch and an if/else chain over random data, the switch over sorted data, and a ternary (AArch64).
 * {@code sampled} uses the listing's samples; {@code unsampled} has none, so every candidate is analysed.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Fork(1)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
public class UnpredictableBranchBenchmark {
    @Param({
        "switch-random.tsv",
        "if-else-random.tsv",
        "switch-sorted.tsv",
        "ternary.tsv",
        "x86/switch-random.tsv",
        "x86/if-else-random.tsv",
        "x86/ternary.tsv"
    })
    public String listing;

    private RecordedListing method;
    private UnpredictableBranchRule rule;

    @Setup
    public void setup() {
        method = RecordedListing.load(listing);
        rule = new UnpredictableBranchRule(method.architecture().branches);
    }

    @Benchmark
    public List<UnpredictableBranches> sampled() {
        return rule.apply(method.code(), method.registers(), method::count);
    }

    @Benchmark
    public List<UnpredictableBranches> unsampled() {
        return rule.apply(method.code(), method.registers());
    }
}
