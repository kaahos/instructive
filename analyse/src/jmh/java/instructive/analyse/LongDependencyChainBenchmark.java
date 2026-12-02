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
 * {@link LongDependencyChainRule} on recorded listings. Arrays.hashCode's recurrence, daxpy's recurrence, and two larger methods (AArch64).
 * {@code sampled} uses the listing's samples; {@code unsampled} has none, so every candidate is analysed.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Fork(1)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
public class LongDependencyChainBenchmark {
    @Param({
        "hash-code-tied.tsv",
        "daxpy-recurrence.tsv",
        "linked-list-sum.tsv",
        "list-add.tsv"
    })
    public String listing;

    private RecordedListing method;
    private LongDependencyChainRule rule;

    @Setup
    public void setup() {
        method = RecordedListing.load(listing);
        rule = new LongDependencyChainRule();
    }

    @Benchmark
    public List<DependencyChain> sampled() {
        return rule.apply(method.code(), method.registers(), method::count);
    }

    @Benchmark
    public List<DependencyChain> unsampled() {
        return rule.apply(method.code(), method.registers());
    }
}
