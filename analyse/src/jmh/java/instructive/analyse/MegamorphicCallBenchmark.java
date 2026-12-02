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
 * {@link MegamorphicCallRule} on recorded listings. An interface call through an itable stub, monomorphic and static calls, and a large method (AArch64).
 * {@code sampled} uses the listing's samples; {@code unsampled} has none, so every candidate is analysed.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Fork(1)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
public class MegamorphicCallBenchmark {
    @Param({
        "megamorphic-call-jdk25.tsv",
        "monomorphic-call.tsv",
        "static-call.tsv",
        "list-add.tsv",
        "x86/megamorphic-call-jdk25.tsv",
        "x86/monomorphic-call.tsv",
        "x86/list-add.tsv"
    })
    public String listing;

    private RecordedListing method;
    private MegamorphicCallRule rule;

    @Setup
    public void setup() {
        method = RecordedListing.load(listing);
        rule = new MegamorphicCallRule(method.architecture().inlineCaches);
    }

    @Benchmark
    public List<MegamorphicCall> sampled() {
        return rule.apply(method.code(), method::count);
    }

    @Benchmark
    public List<MegamorphicCall> unsampled() {
        return rule.apply(method.code());
    }
}
