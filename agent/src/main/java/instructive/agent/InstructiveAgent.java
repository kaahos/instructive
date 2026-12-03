package instructive.agent;

import java.lang.instrument.Instrumentation;
import java.lang.reflect.InvocationTargetException;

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
     */
    public static synchronized void agentmain(String args, Instrumentation instrumentation) {
        if (classLoader != null || NativeLibraryLoader.isLoaded()) {
            return;
        }
        AgentClassLoader loader = AgentClassLoader.forAgentJar();
        try {
            Class.forName(ContinuousProfiler.class.getName(), true, loader).getMethod("start").invoke(null);
        } catch (InvocationTargetException e) {
            throw new IllegalStateException("Failed to start the sampler", e.getCause());
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("The agent jar has no usable " + ContinuousProfiler.class.getName(), e);
        }
        classLoader = loader;
    }

    /** The class loader the attached agent's classes were loaded by, or null if not attached. */
    static synchronized ClassLoader classLoader() {
        return classLoader;
    }
}
