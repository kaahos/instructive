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
 * {@link CardMarkRule} on recorded listings. Serial/Parallel card marks, unconditional and conditional, plus int stores and a G1 loop without them.
 * {@code sampled} uses the listing's samples; {@code unsampled} has none, so every candidate is analysed.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Fork(1)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
public class CardMarkBenchmark {
    @Param({
        "card-mark.tsv",
        "card-mark-conditional.tsv",
        "store-ints.tsv",
        "list-add.tsv",
        "x86/card-mark.tsv",
        "x86/card-mark-conditional.tsv",
        "x86/store-ints.tsv",
        "x86/list-add.tsv"
    })
    public String listing;

    private RecordedListing method;
    private CardMarkRule rule;

    @Setup
    public void setup() {
        method = RecordedListing.load(listing);
        rule = new CardMarkRule(method.architecture().cardMarks);
    }

    @Benchmark
    public List<CardMarkInLoop> sampled() {
        return rule.apply(method.code(), method.registers(), method::count);
    }

    @Benchmark
    public List<CardMarkInLoop> unsampled() {
        return rule.apply(method.code(), method.registers());
    }
}
