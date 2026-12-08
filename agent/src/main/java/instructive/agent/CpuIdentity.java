package instructive.agent;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/**
 * The CPU a recording is made on, as its HEADER holds it (see {@code recording/FORMAT.md}):
 * an identification that names the microarchitecture, so the tools can look up what its
 * instructions cost, and the model name. Read from {@code /proc/cpuinfo} on Linux and with
 * {@code sysctl} on macOS; empty where neither is available.
 *
 * @param id   {@code x86 <vendor> <family> <model> <stepping>}, {@code arm
 *             <implementer>:<part>[,...]}, {@code translated}, or empty
 * @param name the model name, or empty
 */
record CpuIdentity(String id, String name) {

    static final CpuIdentity UNKNOWN = new CpuIdentity("", "");

    /** This machine's CPU, as the JVM's code runs on it. */
    static CpuIdentity current() {
        try {
            String mac = Sampler.cpu();
            if (mac != null) {
                int tab = mac.indexOf('\t');
                return tab < 0 ? UNKNOWN : new CpuIdentity(mac.substring(0, tab), mac.substring(tab + 1).trim());
            }
            Path cpuinfo = Path.of("/proc/cpuinfo");
            if (Files.isReadable(cpuinfo)) {
                return fromCpuinfo(Files.readString(cpuinfo, StandardCharsets.ISO_8859_1),
                        System.getProperty("os.arch", ""));
            }
        } catch (IOException | RuntimeException | UnsatisfiedLinkError unavailable) {
            // Recorded as unknown.
        }
        return UNKNOWN;
    }

    /**
     * The CPU {@code /proc/cpuinfo}'s {@code text} describes, for a JVM of architecture
     * {@code arch}. An x86-64 JVM on a kernel describing Arm cores, or on Rosetta 2's
     * {@code VirtualApple} CPU, is translated.
     */
    static CpuIdentity fromCpuinfo(String text, String arch) {
        String vendor = null;
        String family = null;
        String model = null;
        String stepping = null;
        String name = "";
        String implementer = null;
        Set<String> cores = new LinkedHashSet<>();
        for (String line : text.split("\n")) {
            int colon = line.indexOf(':');
            if (colon < 0) {
                continue;
            }
            String key = line.substring(0, colon).trim();
            String value = line.substring(colon + 1).trim();
            switch (key) {
                case "vendor_id" -> vendor = vendor == null ? value : vendor;
                case "cpu family" -> family = family == null ? value : family;
                case "model" -> model = model == null ? value : model;
                case "stepping" -> stepping = stepping == null ? value : stepping;
                case "model name" -> name = name.isEmpty() ? value : name;
                case "CPU implementer" -> implementer = value.toLowerCase(Locale.ROOT);
                case "CPU part" -> {
                    if (implementer != null) {
                        cores.add(implementer + ":" + value.toLowerCase(Locale.ROOT));
                    }
                }
                default -> {
                    // Not needed.
                }
            }
        }
        boolean x86Jvm = arch.equals("amd64") || arch.equals("x86_64");
        if (!cores.isEmpty()) {
            return x86Jvm ? new CpuIdentity("translated", name) : new CpuIdentity("arm " + String.join(",", cores), name);
        }
        if ("VirtualApple".equals(vendor)) {
            // Rosetta 2 in a Linux virtual machine (Docker on Apple silicon).
            return new CpuIdentity("translated", name);
        }
        if (vendor != null && family != null && model != null) {
            return new CpuIdentity("x86 " + vendor + " " + family + " " + model + " " + (stepping == null ? "?" : stepping),
                    name);
        }
        return new CpuIdentity("", name);
    }
}
