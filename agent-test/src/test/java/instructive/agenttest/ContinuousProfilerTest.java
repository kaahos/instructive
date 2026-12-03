package instructive.agenttest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import instructive.agent.ContinuousProfiler;
import instructive.agent.Sampler;
import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class ContinuousProfilerTest {
    @AfterEach
    void stop() throws InterruptedException {
        ContinuousProfiler.stop();
        Sampler.stop();
    }

    @Test
    void samplesAndResetsOnSchedule() throws InterruptedException {
        long before = ContinuousProfiler.resets();
        assertTrue(ContinuousProfiler.start(Duration.ofMillis(50)));
        assertTrue(ContinuousProfiler.isRunning());
        assertTrue(Sampler.isRunning());
        assertFalse(ContinuousProfiler.start(Duration.ofMillis(50)));

        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (ContinuousProfiler.resets() - before < 3 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertTrue(ContinuousProfiler.resets() - before >= 3, "expected 3 resets in 10 seconds");

        assertTrue(ContinuousProfiler.stop());
        assertFalse(ContinuousProfiler.isRunning());
        assertFalse(Sampler.isRunning());
        assertFalse(ContinuousProfiler.stop());
        long after = ContinuousProfiler.resets();
        Thread.sleep(200);
        assertEquals(after, ContinuousProfiler.resets(), "reset after stopping");
    }

    @Test
    void rejectsNonPositivePeriods() {
        assertThrows(IllegalArgumentException.class, () -> ContinuousProfiler.start(Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> ContinuousProfiler.start(Duration.ofSeconds(-1)));
        assertFalse(ContinuousProfiler.isRunning());
    }
}
