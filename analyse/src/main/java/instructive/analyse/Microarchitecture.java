package instructive.analyse;

import instructive.analyse.aarch64.Aarch64Cores;
import instructive.analyse.x86.X86Cores;
import instructive.recording.Environment;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * The microarchitecture a recording was made on, as an LLVM CPU with a cost table, named
 * from the CPU identification in its environment. When that is missing (recordings before
 * format 1.1, JVMs other tools can't ask), unknown, or of code run by a translator, a
 * common core of the architecture is assumed, and {@link #assumed()} says so.
 *
 * @param costs   the cost table
 * @param assumed whether the CPU was assumed rather than identified
 * @param reason  how it was chosen, for reports: {@code identified as znver3 (AMD EPYC
 *                7763 64-Core Processor)}, {@code assumed neoverse-n1: CPU not recorded}
 */
public record Microarchitecture(InstructionCosts costs, boolean assumed, String reason) {

    /** The core assumed for AArch64 when the CPU can't be identified: Graviton2's, Altra's. */
    public static final String DEFAULT_AARCH64 = "neoverse-n1";

    /** The core assumed for x86-64 when the CPU can't be identified. */
    public static final String DEFAULT_X86 = "skylake";

    /**
     * The microarchitecture of {@code environment}'s CPU, or empty if its architecture has no
     * cost tables.
     */
    public static Optional<Microarchitecture> of(Environment environment) {
        String arch = environment.osArch().toLowerCase(Locale.ROOT);
        String fallback = switch (arch) {
            case "aarch64", "arm64" -> DEFAULT_AARCH64;
            case "amd64", "x86_64" -> DEFAULT_X86;
            default -> null;
        };
        if (fallback == null) {
            return Optional.empty();
        }
        String id = environment.cpu();
        String name = environment.cpuName();
        String why;
        if (id.equals("translated")) {
            why = "x86-64 code translated to another architecture" + (name.isEmpty() ? "" : " (" + name + ")");
        } else {
            Optional<String> cpu = identify(id, name);
            Optional<InstructionCosts> costs = cpu.flatMap(InstructionCosts::forCpu)
                    .filter(table -> sameArchitecture(table.architecture(), arch));
            if (costs.isPresent()) {
                return Optional.of(new Microarchitecture(costs.get(), false,
                        "identified as " + cpu.get() + (name.isEmpty() ? "" : " (" + name + ")")));
            }
            why = id.isEmpty() && name.isEmpty() ? "CPU not recorded"
                    : "CPU not recognised (" + (id + " " + name).trim() + ")";
        }
        return Optional.of(new Microarchitecture(InstructionCosts.forCpu(fallback).orElseThrow(), true,
                "assumed " + fallback + ": " + why));
    }

    /**
     * The common core assumed for an {@code os.arch} when nothing says which CPU it was, or
     * empty if the architecture has no cost tables.
     */
    public static Optional<Microarchitecture> assumedFor(String arch) {
        return of(new Environment(0, "", "", arch, "", 0, "", "", "", 0, "", 0,
                arch.equalsIgnoreCase("aarch64") || arch.equalsIgnoreCase("arm64") ? 2 : 0, List.of()));
    }

    /** The LLVM CPU an identification and model name name, as {@link Environment#cpu()} holds them. */
    static Optional<String> identify(String id, String name) {
        String[] words = id.split(" ");
        if (words[0].equals("x86") && words.length >= 4) {
            try {
                return X86Cores.of(words[1], Integer.parseInt(words[2]), Integer.parseInt(words[3]));
            } catch (NumberFormatException e) {
                return Optional.empty();
            }
        }
        if (words[0].equals("arm") && words.length == 2) {
            // Several kinds of core (big.LITTLE): the first recognised. Code runs on all of
            // them, but the big cores do most of the work, and are listed first only by luck,
            // so prefer a core that isn't a little one.
            Optional<String> little = Optional.empty();
            for (String core : words[1].split(",")) {
                Optional<String> cpu = Aarch64Cores.ofPart(core);
                if (cpu.isPresent()) {
                    if (!isLittle(cpu.get())) {
                        return cpu;
                    }
                    little = little.or(() -> cpu);
                }
            }
            if (little.isPresent()) {
                return little;
            }
        }
        return Aarch64Cores.ofName(name);
    }

    private static boolean isLittle(String cpu) {
        return cpu.equals("cortex-a53") || cpu.equals("cortex-a55") || cpu.equals("cortex-a510")
                || cpu.equals("cortex-a520");
    }

    private static boolean sameArchitecture(String table, String arch) {
        return table.equals("aarch64") ? arch.equals("aarch64") || arch.equals("arm64")
                : arch.equals("amd64") || arch.equals("x86_64");
    }
}
