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
 * {@link LowIpcRule} on recorded listings, on Neoverse N1's and Skylake's costs: a loop
 * without branches (the hashCode chain), a loop forking into 16 paths (an if/else chain) and
 * a method without a sampled loop (three remainders). {@code sampled} uses the listing's
 * samples; {@code unsampled} has none, so the region is the method from its entry.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Fork(1)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
public class LowIpcBenchmark {
    @Param({
        "hash-code.tsv",
        "if-else-random.tsv",
        "slow-remainders.tsv",
        "x86/hash-code.tsv",
        "x86/if-else-random.tsv",
        "x86/slow-remainders.tsv"
    })
    public String listing;

    private RecordedListing method;
    private LowIpcRule rule;

    @Setup
    public void setup() {
        method = RecordedListing.load(listing);
        boolean x86 = method.architecture() == RecordedListing.Architecture.X86;
        rule = new LowIpcRule(InstructionCosts.forCpu(x86 ? "skylake" : "neoverse-n1").orElseThrow(),
                method.architecture().branches);
    }

    @Benchmark
    public List<InferredIpc> sampled() {
        return rule.apply(method.code(), method.registers(), method::count);
    }

    @Benchmark
    public List<InferredIpc> unsampled() {
        return rule.apply(method.code(), method.registers(), instruction -> 0);
    }
}
