package instructive.agent;

import java.time.Duration;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Keeps the {@link Sampler} running indefinitely by starting a new sampling window
 * ({@link Sampler#resetCounts()}) on a schedule, by default once a minute. Per-instruction
 * counts saturate at {@link InstructionProfile#MAX_COUNT}, about 11 minutes of samples at
 * one PC, so without resets a long-running profile's hottest instructions stop counting.
 */
public final class ContinuousProfiler {
    /** How often counts are reset unless {@link #start(Duration)} says otherwise. */
    public static final Duration DEFAULT_RESET_PERIOD = Duration.ofMinutes(1);

    private static final AtomicLong RESETS = new AtomicLong();

    private static ScheduledExecutorService scheduler;

    private ContinuousProfiler() {}

    /**
     * Starts sampling and resets the counts every {@link #DEFAULT_RESET_PERIOD}; returns
     * {@code false} if already started.
     *
     * @throws IllegalStateException if the CPU timer could not be started
     */
    public static boolean start() {
        return start(DEFAULT_RESET_PERIOD);
    }

    /**
     * Starts sampling and resets the counts every {@code resetPeriod}, the first time one
     * period from now; returns {@code false} if already started.
     *
     * @throws IllegalArgumentException if {@code resetPeriod} isn't positive
     * @throws IllegalStateException if the CPU timer could not be started
     */
    public static synchronized boolean start(Duration resetPeriod) {
        if (resetPeriod.isNegative() || resetPeriod.isZero()) {
            throw new IllegalArgumentException("reset period must be positive: " + resetPeriod);
        }
        if (scheduler != null) {
            return false;
        }
        Sampler.start();
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1, task -> {
            Thread thread = new Thread(task, "instructive-reset");
            thread.setDaemon(true);
            return thread;
        });
        executor.setRemoveOnCancelPolicy(true);
        long nanos = resetPeriod.toNanos();
        executor.scheduleAtFixedRate(ContinuousProfiler::reset, nanos, nanos, TimeUnit.NANOSECONDS);
        scheduler = executor;
        return true;
    }

    // An exception escaping a periodic task would cancel every later reset.
    private static void reset() {
        try {
            Sampler.resetCounts();
            RESETS.incrementAndGet();
        } catch (RuntimeException e) {
            // Try again next period.
        }
    }

    /**
     * Stops resetting, waiting for a reset in progress to finish, and stops sampling;
     * returns {@code false} if not started.
     */
    public static synchronized boolean stop() throws InterruptedException {
        if (scheduler == null) {
            return false;
        }
        scheduler.shutdown();
        scheduler.awaitTermination(1, TimeUnit.MINUTES);
        scheduler = null;
        Sampler.stop();
        return true;
    }

    public static synchronized boolean isRunning() {
        return scheduler != null;
    }

    /** Resets done by the schedule since the class was loaded. */
    public static long resets() {
        return RESETS.get();
    }
}
