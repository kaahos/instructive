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
 * {@link MissedVectorisationRule} on recorded listings. Unrolled loops left scalar (daxpy with offsets, intersect without superword), a vectorised daxpy and a recurrence.
 * {@code sampled} uses the listing's samples; {@code unsampled} has none, so every candidate is analysed.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Fork(1)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
public class MissedVectorisationBenchmark {
    @Param({
        "daxpy.tsv",
        "daxpy-offsets.tsv",
        "daxpy-recurrence.tsv",
        "intersect-no-superword.tsv",
        "x86/daxpy.tsv",
        "x86/daxpy-offsets.tsv",
        "x86/daxpy-recurrence.tsv",
        "x86/intersect-no-superword.tsv"
    })
    public String listing;

    private RecordedListing method;
    private MissedVectorisationRule rule;

    @Setup
    public void setup() {
        method = RecordedListing.load(listing);
        rule = new MissedVectorisationRule(method.architecture().vectorisation);
    }

    @Benchmark
    public List<MissedVectorisation> sampled() {
        return rule.apply(method.code(), method.registers(), method::count);
    }

    @Benchmark
    public List<MissedVectorisation> unsampled() {
        return rule.apply(method.code(), method.registers());
    }
}
