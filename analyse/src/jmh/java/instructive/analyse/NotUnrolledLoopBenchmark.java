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
 * {@link NotUnrolledLoopRule} on recorded listings. Loops kept from unrolling by a call in their condition, and unrolled (vectorised, SVE) loops (AArch64).
 * {@code sampled} uses the listing's samples; {@code unsampled} has none, so every candidate is analysed.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Fork(1)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
public class NotUnrolledLoopBenchmark {
    @Param({
        "sum-with-call-in-condition.tsv",
        "add-with-call-in-condition.tsv",
        "sum.tsv",
        "add-sve.tsv",
        "x86/sum-with-call-in-condition.tsv",
        "x86/add-with-call-in-condition.tsv",
        "x86/sum.tsv"
    })
    public String listing;

    private RecordedListing method;
    private NotUnrolledLoopRule rule;

    @Setup
    public void setup() {
        method = RecordedListing.load(listing);
        rule = new NotUnrolledLoopRule(method.architecture().induction);
    }

    @Benchmark
    public List<NotUnrolledLoop> sampled() {
        return rule.apply(method.code(), method.registers(), method::count);
    }

    @Benchmark
    public List<NotUnrolledLoop> unsampled() {
        return rule.apply(method.code(), method.registers());
    }
}
