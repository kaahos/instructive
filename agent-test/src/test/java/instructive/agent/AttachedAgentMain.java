package instructive.agent;

/**
 * Run in a JVM of its own without the agent, by {@code instructive.agenttest.AgentClassLoaderTest}:
 * bootstraps the sampler as {@link InstructiveAgent#agentmain} does when the agent is
 * attached, checks it, and exits 0 on success. Stopping the profiler finishes the
 * recording, which the test reads. In this package to reach the agent's
 * class loader.
 */
public final class AttachedAgentMain {
    // args[0], if given, is the agent's options.
    public static void main(String[] args) throws Exception {
        String options = args.length > 0 ? args[0] : "";
        InstructiveAgent.agentmain(options, null);
        ClassLoader loader = InstructiveAgent.classLoader();
        check(loader instanceof AgentClassLoader, "agentmain created no AgentClassLoader: " + loader);

        Class<?> sampler = Class.forName(Sampler.class.getName(), false, loader);
        check(sampler.getClassLoader() == loader, "Sampler wasn't defined by the agent's loader");
        check(sampler != Sampler.class, "Sampler is the system class loader's");
        check(!NativeLibraryLoader.isLoaded(), "the system class loader loaded the library");

        Class<?> profiler = Class.forName(ContinuousProfiler.class.getName(), false, loader);
        check(profiler.getClassLoader() == loader, "ContinuousProfiler wasn't defined by the agent's loader");
        check((Boolean) profiler.getMethod("isRunning").invoke(null), "agentmain didn't start continuous profiling");
        check((Boolean) sampler.getMethod("isRunning").invoke(null), "agentmain didn't start the sampler");
        burnCpu(200);
        check((Boolean) profiler.getMethod("stop").invoke(null), "continuous profiling didn't stop");
        check(!(Boolean) sampler.getMethod("isRunning").invoke(null), "the sampler kept running");
        long ticks = (Long) sampler.getMethod("cpuTicks").invoke(null);
        check(ticks > 0, "no CPU timer ticks while the agent's sampler ran");

        // Attaching again changes nothing.
        InstructiveAgent.agentmain(options, null);
        check(InstructiveAgent.classLoader() == loader, "a second agentmain replaced the loader");

        // A second copy of the library, in the system class loader, is refused.
        try {
            NativeLibraryLoader.load();
            check(false, "the system class loader loaded the library too");
        } catch (UnsatisfiedLinkError expected) {
            check(expected.getMessage().contains("already loaded"), "unexpected error: " + expected);
        }
        System.out.println("OK");
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            System.err.println(message);
            System.exit(1);
        }
    }

    private static void burnCpu(long millis) {
        long deadline = System.nanoTime() + millis * 1_000_000;
        long x = 0;
        while (System.nanoTime() < deadline) {
            x += x * 31 + 7;
        }
        if (x == 42) {
            System.out.println(x);
        }
    }
}
