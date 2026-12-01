package instructive.agenttest;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

import instructive.agent.Sampler;
import java.lang.management.ManagementFactory;
import java.util.HashMap;
import java.util.SplittableRandom;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Loops whose boxes C2's escape analysis can remove, run with it turned off
 * ({@code -XX:-DoEscapeAnalysis}, set by the {@code noEscapeAnalysisTest} task), so they
 * allocate on every JDK and machine. With it on, whether they do depends on the JDK and
 * on what C2 inlines: a {@code HashMap} lookup's boxed key was removed on JDK 17 and, on a
 * GitHub Actions arm64 runner, on JDK 21, but allocated on JDK 21 elsewhere and on JDK 25;
 * a boxed sum is removed from JDK 25.
 */
@Tag("no-escape-analysis")
class EscapeAnalysisDisabledTest {

    @BeforeAll
    static void onlyOnASupportedArchitectureWithoutEscapeAnalysis() {
        AllocationInLoopTest.onlyOnASupportedArchitecture();
        assumeTrue(ManagementFactory.getRuntimeMXBean().getInputArguments().contains("-XX:-DoEscapeAnalysis"),
                "needs -XX:-DoEscapeAnalysis");
    }

    @AfterEach
    void stopSampler() {
        Sampler.stop();
    }

    /**
     * {@code map.get(key)} with an {@code int} key: the key is boxed for the lookup. The
     * keys come from a random number generator, from 1,000 up so they're outside
     * {@code Integer}'s cache, and every one is in the map.
     */
    @Test
    void findsKeysBoxedForHashMapLookups() {
        HashMap<Integer, String> map = new HashMap<>();
        for (int key = AllocationInLoopTest.KEY_BASE; key < AllocationInLoopTest.KEY_BASE + AllocationInLoopTest.LENGTH; key++) {
            map.put(key, Integer.toString(key));
        }
        SplittableRandom random = new SplittableRandom(42);
        AllocationInLoopTest.assertAllocates(AllocationInLoopTest.profile("lookUpRandomKeys",
                data -> AllocationInLoopTest.lookUpRandomKeys(map, random, data.length)), 16);
    }

    /** {@code Integer sum += data[i]}: a box per partial sum, on JDK 25 too. */
    @Test
    void findsBoxedPartialSums() {
        AllocationInLoopTest.assertAllocates(AllocationInLoopTest.profile("sumBoxed", AllocationInLoopTest::sumBoxed), 16);
    }
}
