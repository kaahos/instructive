package instructive.analyse.x86;

import java.util.Optional;

/**
 * Names x86-64 cores as LLVM's CPUs from CPUID's vendor, family and model, as LLVM's host
 * detection ({@code getHostCPUName}) does, for the cores servers and desktops run JVMs on.
 */
public final class X86Cores {

    private X86Cores() {}

    /** The LLVM CPU, or empty if the core isn't one recognised here. */
    public static Optional<String> of(String vendor, int family, int model) {
        return Optional.ofNullable(switch (vendor) {
            case "GenuineIntel" -> family == 6 ? intel(model) : null;
            case "AuthenticAMD" -> amd(family, model);
            case "HygonGenuine" -> family == 0x18 ? "znver1" : null;
            default -> null;
        });
    }

    private static String intel(int model) {
        return switch (model) {
            case 0x2a, 0x2d -> "sandybridge";
            case 0x3a, 0x3e -> "ivybridge";
            case 0x3c, 0x3f, 0x45, 0x46 -> "haswell";
            case 0x3d, 0x47, 0x4f, 0x56 -> "broadwell";
            case 0x4e, 0x5e, 0x8e, 0x9e, 0xa5, 0xa6 -> "skylake";
            // Skylake-SP, Cascade Lake and Cooper Lake share a model; the stepping tells them
            // apart, but not LLVM's scheduling.
            case 0x55 -> "skylake-avx512";
            case 0x66 -> "cannonlake";
            case 0x7d, 0x7e -> "icelake-client";
            case 0x6a, 0x6c -> "icelake-server";
            case 0x8c, 0x8d -> "tigerlake";
            case 0xa7 -> "rocketlake";
            case 0x97, 0x9a -> "alderlake";
            case 0xb7, 0xba, 0xbf -> "raptorlake";
            case 0xaa, 0xac -> "meteorlake";
            case 0xc5, 0xb5, 0xc6 -> "arrowlake";
            case 0xbd -> "lunarlake";
            case 0xcc -> "pantherlake";
            case 0x8f -> "sapphirerapids";
            case 0xcf -> "emeraldrapids";
            case 0xad, 0xae -> "graniterapids";
            case 0xaf -> "sierraforest";
            case 0xb6 -> "grandridge";
            case 0xdd -> "clearwaterforest";
            case 0x5c, 0x5f, 0x7a -> "goldmont";
            case 0x86, 0x96, 0x9c -> "tremont";
            default -> null;
        };
    }

    private static String amd(int family, int model) {
        return switch (family) {
            case 0x17 -> model >= 0x30 ? "znver2" : "znver1";
            case 0x19 -> (model >= 0x10 && model <= 0x1f) || (model >= 0x60 && model <= 0x7f)
                    || (model >= 0xa0 && model <= 0xaf) ? "znver4" : "znver3";
            case 0x1a -> "znver5";
            default -> null;
        };
    }
}
