package instructive.agenttest;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedList;
import java.util.List;
import java.util.Random;
import java.util.TreeSet;

/**
 * The JVM {@link CommandLineToolTest} attaches to, started without the agent: it sums a
 * {@code LinkedList<Integer>} on a thread of its own, forever, and answers on standard
 * output to commands on standard input, describing what the agent has left in it:
 *
 * <ul>
 *   <li>{@code check}: {@code threads=<agent threads> properties=<agent properties>
 *       sigprof=<caught|default|unknown>}, the last from {@code SigCgt} in
 *       {@code /proc/self/status} on Linux.
 *   <li>{@code gc}: runs a full collection and prints {@code unloaded=<classes unloaded so
 *       far>}.
 * </ul>
 */
public final class CliTarget {
    // Linux numbers SIGPROF 27; SigCgt's bit n - 1 is set while signal n is caught.
    private static final int SIGPROF = 27;

    private static volatile long sink;

    public static void main(String[] args) throws IOException {
        LinkedList<Integer> list = new LinkedList<>();
        Random random = new Random(1);
        for (int i = 0; i < 100_000; i++) {
            list.add(random.nextInt(1000));
        }
        Thread worker = new Thread(() -> {
            while (true) {
                sink += sum(list);
            }
        }, "worker");
        worker.setDaemon(true);
        worker.start();
        System.out.println("ready " + ProcessHandle.current().pid());
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        for (String line; (line = in.readLine()) != null; ) {
            switch (line.trim()) {
                case "check" -> System.out.println("threads=" + agentThreads() + " properties=" + agentProperties()
                        + " sigprof=" + sigprof());
                case "gc" -> {
                    System.gc();
                    System.out.println("unloaded=" + ManagementFactory.getClassLoadingMXBean().getUnloadedClassCount());
                }
                default -> System.out.println("unknown command " + line);
            }
            System.out.flush();
        }
    }

    // Kept out of line, so it is a compiled method of its own.
    static long sum(List<Integer> list) {
        long sum = 0;
        for (int value : list) {
            sum += value;
        }
        return sum;
    }

    private static TreeSet<String> agentThreads() {
        TreeSet<String> names = new TreeSet<>();
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            if (thread.getName().startsWith("instructive")) {
                names.add(thread.getName());
            }
        }
        return names;
    }

    private static TreeSet<String> agentProperties() {
        TreeSet<String> names = new TreeSet<>();
        for (String name : System.getProperties().stringPropertyNames()) {
            if (name.startsWith("instructive")) {
                names.add(name);
            }
        }
        return names;
    }

    private static String sigprof() throws IOException {
        Path status = Path.of("/proc/self/status");
        if (!Files.exists(status)) {
            return "unknown";
        }
        for (String line : Files.readAllLines(status)) {
            if (line.startsWith("SigCgt:")) {
                long caught = Long.parseUnsignedLong(line.substring("SigCgt:".length()).trim(), 16);
                return (caught & (1L << (SIGPROF - 1))) != 0 ? "caught" : "default";
            }
        }
        return "unknown";
    }
}
