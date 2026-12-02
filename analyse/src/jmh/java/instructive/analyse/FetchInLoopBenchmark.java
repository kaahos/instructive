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
 * {@link FetchInLoopRule} on recorded listings. Atomic updates in loops, with and without LSE, LongAdder, and a plain counter.
 * {@code sampled} uses the listing's samples; {@code unsampled} has none, so every candidate is analysed.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Fork(1)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
public class FetchInLoopBenchmark {
    @Param({
        "atomic-long-add-and-get.tsv",
        "long-adder-add.tsv",
        "atomic-integer-cas-no-lse.tsv",
        "plain-counter.tsv",
        "x86/atomic-long-add-and-get.tsv",
        "x86/long-adder-add.tsv",
        "x86/plain-counter.tsv"
    })
    public String listing;

    private RecordedListing method;
    private FetchInLoopRule rule;

    @Setup
    public void setup() {
        method = RecordedListing.load(listing);
        rule = new FetchInLoopRule(method.architecture().ordering);
    }

    @Benchmark
    public List<FetchInLoop> sampled() {
        return rule.apply(method.code(), method::count);
    }

    @Benchmark
    public List<FetchInLoop> unsampled() {
        return rule.apply(method.code());
    }
}
