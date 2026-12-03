package instructive.agent;

import java.lang.instrument.Instrumentation;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.time.Duration;

/** Java agent entry points. */
public final class InstructiveAgent {
    // The loader holding the attached agent's classes, and with them the native library;
    // kept reachable, or it could be collected, unloading the library and its sampler.
    private static AgentClassLoader classLoader;

    private InstructiveAgent() {}

    /**
     * Loads the native library into the system class loader, where the application's
     * classes, including any that use {@link Sampler}, can reach it.
     */
    public static void premain(String args, Instrumentation instrumentation) {
        NativeLibraryLoader.load();
    }

    /**
     * Creates an {@link AgentClassLoader} and bootstraps the sampler in it: its
     * {@link ContinuousProfiler} is started, which loads the native library through the
     * loader, starts sampling and resets the counts once a minute. Does nothing if the
     * agent was already attached, or the library loaded by the system class loader.
     *
     * <p>Each window is recorded to a file, memory-mapped, which is finished when the JVM
     * shuts down: the file named by the {@code recording=<file>} option ({@code args} is a
     * comma-separated list of options), or by default {@code instructive-<pid>.rec} in the
     * working directory.
     */
    public static synchronized void agentmain(String args, Instrumentation instrumentation) {
        if (classLoader != null || NativeLibraryLoader.isLoaded()) {
            return;
        }
        Path recording = recordingFile(args, ProcessHandle.current().pid());
        AgentClassLoader loader = AgentClassLoader.forAgentJar();
        try {
            Class<?> profiler = Class.forName(ContinuousProfiler.class.getName(), true, loader);
            Object period = profiler.getField("DEFAULT_RESET_PERIOD").get(null);
            profiler.getMethod("start", Duration.class, Path.class).invoke(null, period, recording);
            Method stop = profiler.getMethod("stop");
            Runtime.getRuntime().addShutdownHook(new Thread(() -> stopRecording(stop, recording),
                    "instructive-recording"));
        } catch (InvocationTargetException e) {
            throw new IllegalStateException("Failed to start the sampler", e.getCause());
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("The agent jar has no usable " + ContinuousProfiler.class.getName(), e);
        }
        classLoader = loader;
    }

    // The file named by a recording=<file> option, else instructive-<pid>.rec.
    static Path recordingFile(String args, long pid) {
        Path file = Path.of("instructive-" + pid + ".rec");
        if (args == null) {
            return file;
        }
        for (String option : args.split(",")) {
            String trimmed = option.trim();
            if (trimmed.startsWith("recording=") && trimmed.length() > "recording=".length()) {
                file = Path.of(trimmed.substring("recording=".length()));
            }
        }
        return file;
    }

    private static void stopRecording(Method stop, Path recording) {
        try {
            stop.invoke(null);
        } catch (InvocationTargetException e) {
            System.err.println("instructive: failed to write the recording to " + recording + ": " + e.getCause());
        } catch (ReflectiveOperationException e) {
            System.err.println("instructive: failed to stop the profiler: " + e);
        }
    }

    /** The class loader the attached agent's classes were loaded by, or null if not attached. */
    static synchronized ClassLoader classLoader() {
        return classLoader;
    }
}
