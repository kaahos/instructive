package instructive.agent;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Path;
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

    // How many files of one recording's base name are tried before giving up on an epoch.
    private static final int NAME_ATTEMPTS = 1000;

    // When recording: the base name of each epoch's file, the next epoch's number, and the
    // recorder writing the current epoch's file (null if it couldn't be created). Used by
    // the reset thread and by start and stop, which run before it starts and after it ends.
    private static Path recordingBase;
    private static long epoch;
    private static volatile Recorder recorder;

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
    public static boolean start(Duration resetPeriod) {
        return start(resetPeriod, null);
    }

    /**
     * Starts sampling and resets the counts every {@code resetPeriod}, the first time one
     * period from now, and records each epoch (the window between two resets) to a file of
     * its own, in the format of {@code recording/FORMAT.md}: {@link #epochFile} of
     * {@code recording} and the epoch's number, counting from 0, so {@code profile.rec}
     * becomes {@code profile-0.rec}, {@code profile-1.rec}... Before each reset a
     * {@link Recorder} writes the window's sampled methods into the epoch's memory-mapped
     * file and finishes it, and {@link #stop()} does the same for the last epoch. Files are
     * only ever created, never overwritten or appended to: a number whose file already
     * exists is skipped. Returns {@code false} if already started.
     *
     * @param recording the base name of the epochs' files; null not to record
     * @throws IllegalArgumentException if {@code resetPeriod} isn't positive
     * @throws IllegalStateException if the CPU timer could not be started
     * @throws UncheckedIOException if the first epoch's file couldn't be created
     */
    public static synchronized boolean start(Duration resetPeriod, Path recording) {
        if (resetPeriod.isNegative() || resetPeriod.isZero()) {
            throw new IllegalArgumentException("reset period must be positive: " + resetPeriod);
        }
        if (scheduler != null) {
            return false;
        }
        if (recording != null) {
            recordingBase = recording;
            epoch = 0;
            try {
                recorder = nextRecorder();
            } catch (IOException e) {
                recordingBase = null;
                throw new UncheckedIOException("Failed to create a recording file named after " + recording, e);
            }
        }
        Sampler.start();
        // Counts from before starting don't belong to the first window.
        if (recording != null) {
            Sampler.resetCounts();
        }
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
            try {
                finishEpoch();
            } catch (UncheckedIOException e) {
                // This epoch's file is lost; the next one is still created.
            }
            Sampler.resetCounts();
            RESETS.incrementAndGet();
            if (recordingBase != null) {
                try {
                    recorder = nextRecorder();
                } catch (IOException e) {
                    // This epoch isn't recorded; the next reset tries the next file.
                }
            }
        } catch (RuntimeException e) {
            // Try again next period.
        }
    }

    // Writes the current epoch's window and finishes its file.
    private static void finishEpoch() throws UncheckedIOException {
        Recorder recording = recorder;
        recorder = null;
        if (recording == null) {
            return;
        }
        try {
            try {
                recording.capture();
            } finally {
                recording.close();
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to finish the recording", e);
        }
    }

    // A recorder for the next epoch, in the next file of the recording's name that doesn't
    // exist yet.
    private static Recorder nextRecorder() throws IOException {
        IOException failure = null;
        for (int attempt = 0; attempt < NAME_ATTEMPTS; attempt++) {
            Path file = epochFile(recordingBase, epoch++);
            try {
                return Recorder.create(file);
            } catch (FileAlreadyExistsException taken) {
                failure = taken;
            }
        }
        throw failure;
    }

    /**
     * The file epoch {@code epoch} of a recording named {@code base} is written to: the
     * epoch's number appended to the name, before its extension if it has one
     * ({@code profile.rec} to {@code profile-3.rec}), in the same directory.
     */
    public static Path epochFile(Path base, long epoch) {
        String name = base.getFileName().toString();
        int dot = name.lastIndexOf('.');
        String numbered = dot > 0 ? name.substring(0, dot) + "-" + epoch + name.substring(dot) : name + "-" + epoch;
        return base.resolveSibling(numbered);
    }

    /**
     * Stops resetting, waiting for a reset in progress to finish, and stops sampling;
     * returns {@code false} if not started. When recording, writes the last epoch's window
     * and finishes its file.
     *
     * @throws UncheckedIOException if the recording couldn't be finished; sampling is
     *     stopped anyway
     */
    public static synchronized boolean stop() throws InterruptedException {
        if (scheduler == null) {
            return false;
        }
        scheduler.shutdown();
        scheduler.awaitTermination(1, TimeUnit.MINUTES);
        scheduler = null;
        recordingBase = null;
        try {
            finishEpoch();
        } finally {
            Sampler.stop();
        }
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
