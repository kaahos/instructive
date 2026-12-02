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
 * {@link AllocationInLoopRule} on recorded listings. TLAB allocations in loops: boxing, list appends, new objects, and loops that don't allocate.
 * {@code sampled} uses the listing's samples; {@code unsampled} has none, so every candidate is analysed.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Fork(1)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
public class AllocationInLoopBenchmark {
    @Param({
        "list-add.tsv",
        "new-pairs.tsv",
        "sum-boxed.tsv",
        "copy-ints.tsv",
        "hash-map-lookup.tsv",
        "x86/list-add.tsv",
        "x86/new-pairs.tsv",
        "x86/sum-boxed.tsv",
        "x86/copy-ints.tsv"
    })
    public String listing;

    private RecordedListing method;
    private AllocationInLoopRule rule;

    @Setup
    public void setup() {
        method = RecordedListing.load(listing);
        rule = new AllocationInLoopRule(method.architecture().allocation);
    }

    @Benchmark
    public List<AllocationInLoop> sampled() {
        return rule.apply(method.code(), method.registers(), method::count);
    }

    @Benchmark
    public List<AllocationInLoop> unsampled() {
        return rule.apply(method.code(), method.registers());
    }
}
