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
 * {@link FailedCheckRule} on recorded listings. Null and range checks that have failed, a loop keeping its range checks, and a clean loop (AArch64).
 * {@code sampled} uses the listing's samples; {@code unsampled} has none, so every candidate is analysed.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Fork(1)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
public class FailedCheckBenchmark {
    @Param({
        "sum-boxes-after-null.tsv",
        "sum-range-after-overflow.tsv",
        "add-with-call-in-condition.tsv",
        "sum-boxes.tsv",
        "x86/sum-boxes-after-null.tsv",
        "x86/sum-range-after-overflow.tsv",
        "x86/add-with-call-in-condition.tsv"
    })
    public String listing;

    private RecordedListing method;
    private FailedCheckRule rule;

    @Setup
    public void setup() {
        method = RecordedListing.load(listing);
        rule = new FailedCheckRule(method.architecture().checks);
    }

    @Benchmark
    public List<FailedCheck> sampled() {
        return rule.apply(method.code(), method.registers(), method::count);
    }

    @Benchmark
    public List<FailedCheck> unsampled() {
        return rule.apply(method.code(), method.registers());
    }
}
