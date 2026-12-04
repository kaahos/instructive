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
 * {@link MissedReductionVectorisationRule} on recorded listings. Unrolled scalar sums (a
 * string's chars, a string builder's unswitched loops, an int array), one that wasn't
 * unrolled, and a floating-point sum. {@code sampled} uses the listing's samples;
 * {@code unsampled} has none, so every candidate is analysed.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Fork(1)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
public class MissedReductionVectorisationBenchmark {
    @Param({
        "string-latin1.tsv",
        "string-utf16.tsv",
        "builder-utf16.tsv",
        "sum.tsv",
        "daxpy-sum.tsv",
        "x86/string-latin1.tsv",
        "x86/string-utf16.tsv",
        "x86/builder-utf16.tsv",
        "x86/sum.tsv",
        "x86/daxpy-sum.tsv"
    })
    public String listing;

    private RecordedListing method;
    private MissedReductionVectorisationRule rule;

    @Setup
    public void setup() {
        method = RecordedListing.load(listing);
        rule = new MissedReductionVectorisationRule(method.architecture().vectorisation);
    }

    @Benchmark
    public List<MissedReductionVectorisation> sampled() {
        return rule.apply(method.code(), method.registers(), method::count);
    }

    @Benchmark
    public List<MissedReductionVectorisation> unsampled() {
        return rule.apply(method.code(), method.registers());
    }
}
