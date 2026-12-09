package instructive.analyse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import instructive.recording.Environment;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class MicroarchitectureTest {

    private static Environment environment(String arch, String cpu, String name) {
        return new Environment(0, "Linux", "6.8", arch, "glibc 2.35", 8, "OpenJDK 64-Bit Server VM", "Eclipse Adoptium",
                "25+36", 25, "G1", 1L << 30, arch.equals("aarch64") ? 2 : 0, List.of(), cpu, name);
    }

    private static Microarchitecture of(String arch, String cpu, String name) {
        return Microarchitecture.of(environment(arch, cpu, name)).orElseThrow();
    }

    @Test
    void identifiesX86Cores() {
        assertEquals(Optional.of("icelake-server"), Microarchitecture.identify("x86 GenuineIntel 6 106 6", ""));
        assertEquals(Optional.of("skylake-avx512"), Microarchitecture.identify("x86 GenuineIntel 6 85 7", ""));
        assertEquals(Optional.of("sapphirerapids"), Microarchitecture.identify("x86 GenuineIntel 6 143 8", ""));
        assertEquals(Optional.of("znver3"), Microarchitecture.identify("x86 AuthenticAMD 25 1 1", ""));
        assertEquals(Optional.of("znver4"), Microarchitecture.identify("x86 AuthenticAMD 25 17 1", ""));
        assertEquals(Optional.of("znver2"), Microarchitecture.identify("x86 AuthenticAMD 23 49 0", ""));
        assertEquals(Optional.of("znver5"), Microarchitecture.identify("x86 AuthenticAMD 26 2 0", ""));
        assertEquals(Optional.empty(), Microarchitecture.identify("x86 GenuineIntel 15 4 1", ""));
    }

    @Test
    void identifiesArmCores() {
        assertEquals(Optional.of("neoverse-n1"), Microarchitecture.identify("arm 0x41:0xd0c", ""));
        assertEquals(Optional.of("neoverse-v2"), Microarchitecture.identify("arm 0x41:0xd4f", ""));
        assertEquals(Optional.of("ampere1"), Microarchitecture.identify("arm 0xc0:0xac3", ""));
        // The big core, whichever is listed first.
        assertEquals(Optional.of("cortex-a76"), Microarchitecture.identify("arm 0x41:0xd05,0x41:0xd0b", ""));
        // Docker on an M2 hides the part.
        assertEquals(Optional.of("apple-m1"), Microarchitecture.identify("arm 0x61:0x000", ""));
        assertEquals(Optional.of("apple-m2"), Microarchitecture.identify("", "Apple M2 Pro"));
        assertEquals(Optional.of("apple-m5"), Microarchitecture.identify("", "Apple M7"));
        assertEquals(Optional.empty(), Microarchitecture.identify("arm 0x51:0x001", ""));
    }

    @Test
    void usesTheIdentifiedCoresTable() {
        Microarchitecture graviton2 = of("aarch64", "arm 0x41:0xd0c", "");
        assertFalse(graviton2.assumed());
        assertEquals("neoverse-n1", graviton2.costs().cpu());
        assertEquals("identified as neoverse-n1", graviton2.reason());
        Microarchitecture epyc = of("amd64", "x86 AuthenticAMD 25 1 1", "AMD EPYC 7763 64-Core Processor");
        assertEquals("znver3", epyc.costs().cpu());
        assertEquals("identified as znver3 (AMD EPYC 7763 64-Core Processor)", epyc.reason());
    }

    @Test
    void assumesACommonCoreOtherwise() {
        Microarchitecture old = Microarchitecture.of(new Environment(0, "Linux", "6.8", "aarch64", "", 8, "", "", "", 25,
                "G1", 1L << 30, 2, List.of())).orElseThrow();
        assertTrue(old.assumed());
        assertEquals("assumed neoverse-n1: CPU not recorded", old.reason());
        Microarchitecture rosetta = of("x86_64", "translated", "VirtualApple @ 2.50GHz");
        assertTrue(rosetta.assumed());
        assertEquals("skylake", rosetta.costs().cpu());
        assertTrue(rosetta.reason().contains("translated"), rosetta.reason());
        assertTrue(of("aarch64", "arm 0x51:0x001", "").reason().startsWith("assumed neoverse-n1: CPU not recognised"));
        // An x86 identification can't name an AArch64 table.
        assertTrue(of("aarch64", "x86 AuthenticAMD 25 1 1", "").assumed());
        assertTrue(Microarchitecture.of(environment("riscv64", "", "")).isEmpty());
    }
}
