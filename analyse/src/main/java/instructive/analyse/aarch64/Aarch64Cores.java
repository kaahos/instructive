package instructive.analyse.aarch64;

import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Names Arm cores as LLVM's CPUs, from the MIDR's implementer and part (as Linux's
 * {@code /proc/cpuinfo} gives them, and LLVM's host detection reads them) or, for macOS,
 * the model name.
 */
public final class Aarch64Cores {

    private static final Pattern APPLE = Pattern.compile("Apple M(\\d+)\\b.*");

    // implementer:part, from LLVM's getHostCPUNameForARM and Linux's cputype.h.
    private static final Map<String, String> PARTS = Map.ofEntries(
            // Arm
            Map.entry("0x41:0xd03", "cortex-a53"), Map.entry("0x41:0xd05", "cortex-a55"),
            Map.entry("0x41:0xd07", "cortex-a57"), Map.entry("0x41:0xd08", "cortex-a72"),
            Map.entry("0x41:0xd09", "cortex-a73"), Map.entry("0x41:0xd0a", "cortex-a75"),
            Map.entry("0x41:0xd0b", "cortex-a76"), Map.entry("0x41:0xd0c", "neoverse-n1"),
            Map.entry("0x41:0xd0d", "cortex-a77"), Map.entry("0x41:0xd0e", "cortex-a76"),
            Map.entry("0x41:0xd40", "neoverse-v1"), Map.entry("0x41:0xd41", "cortex-a78"),
            Map.entry("0x41:0xd44", "cortex-x1"), Map.entry("0x41:0xd46", "cortex-a510"),
            Map.entry("0x41:0xd47", "cortex-a710"), Map.entry("0x41:0xd48", "cortex-x2"),
            Map.entry("0x41:0xd49", "neoverse-n2"), Map.entry("0x41:0xd4a", "neoverse-e1"),
            Map.entry("0x41:0xd4b", "cortex-a78c"), Map.entry("0x41:0xd4c", "cortex-x1"),
            Map.entry("0x41:0xd4d", "cortex-a715"), Map.entry("0x41:0xd4e", "cortex-x3"),
            Map.entry("0x41:0xd4f", "neoverse-v2"), Map.entry("0x41:0xd80", "cortex-a520"),
            Map.entry("0x41:0xd81", "cortex-a720"), Map.entry("0x41:0xd82", "cortex-x4"),
            Map.entry("0x41:0xd83", "neoverse-v3ae"), Map.entry("0x41:0xd84", "neoverse-v3"),
            Map.entry("0x41:0xd85", "cortex-x925"), Map.entry("0x41:0xd87", "cortex-a725"),
            Map.entry("0x41:0xd8e", "neoverse-n3"),
            // Cavium/Marvell, Fujitsu, HiSilicon, Ampere
            Map.entry("0x43:0x0af", "thunderx2t99"), Map.entry("0x42:0x516", "thunderx2t99"),
            Map.entry("0x43:0x0b8", "thunderx3t110"), Map.entry("0x46:0x001", "a64fx"),
            Map.entry("0x48:0xd01", "tsv110"), Map.entry("0xc0:0xac3", "ampere1"),
            Map.entry("0xc0:0xac4", "ampere1a"), Map.entry("0xc0:0xac5", "ampere1b"),
            // Apple, as Linux sees it (Asahi, and virtual machines that pass the MIDR on)
            Map.entry("0x61:0x022", "apple-m1"), Map.entry("0x61:0x023", "apple-m1"),
            Map.entry("0x61:0x024", "apple-m1"), Map.entry("0x61:0x025", "apple-m1"),
            Map.entry("0x61:0x028", "apple-m1"), Map.entry("0x61:0x029", "apple-m1"),
            Map.entry("0x61:0x032", "apple-m2"), Map.entry("0x61:0x033", "apple-m2"),
            Map.entry("0x61:0x034", "apple-m2"), Map.entry("0x61:0x035", "apple-m2"),
            Map.entry("0x61:0x038", "apple-m2"), Map.entry("0x61:0x039", "apple-m2"),
            Map.entry("0x61:0x048", "apple-m3"), Map.entry("0x61:0x049", "apple-m3"));

    private Aarch64Cores() {}

    /**
     * The LLVM CPU of a core given as {@code implementer:part} ({@code 0x41:0xd0c}), or
     * empty if unknown.
     */
    public static Optional<String> ofPart(String implementerAndPart) {
        String cpu = PARTS.get(implementerAndPart);
        if (cpu == null && implementerAndPart.startsWith("0x61:")) {
            // Apple's, with a part Linux doesn't know or a virtual machine hides (Docker on
            // an M2 shows 0x000): LLVM has one model for every Apple core.
            cpu = "apple-m1";
        }
        return Optional.ofNullable(cpu);
    }

    /** The LLVM CPU an Apple model name ({@code Apple M2 Pro}) names, or empty. */
    public static Optional<String> ofName(String name) {
        Matcher m = APPLE.matcher(name);
        if (!m.matches()) {
            return Optional.empty();
        }
        // LLVM has one model for them all; a newer chip is the newest it knows.
        int generation = Math.min(Integer.parseInt(m.group(1)), 5);
        return Optional.of("apple-m" + Math.max(generation, 1));
    }
}
