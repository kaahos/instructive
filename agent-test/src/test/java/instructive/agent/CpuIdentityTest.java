package instructive.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.util.Locale;
import org.junit.jupiter.api.Test;

/** Reads the CPU's identification from /proc/cpuinfo as the kernels print it. */
class CpuIdentityTest {

    private static final String INTEL = """
            processor	: 0
            vendor_id	: GenuineIntel
            cpu family	: 6
            model		: 106
            model name	: Intel(R) Xeon(R) Platinum 8375C CPU @ 2.90GHz
            stepping	: 6

            processor	: 1
            vendor_id	: GenuineIntel
            cpu family	: 6
            model		: 106
            model name	: Intel(R) Xeon(R) Platinum 8375C CPU @ 2.90GHz
            stepping	: 6
            """;

    // Graviton2: no model name on AArch64.
    private static final String NEOVERSE_N1 = """
            processor	: 0
            BogoMIPS	: 243.75
            Features	: fp asimd evtstrm aes pmull sha1 sha2 crc32 atomics fphp asimdhp cpuid asimdrdm lrcpc dcpop asimddp ssbs
            CPU implementer	: 0x41
            CPU architecture: 8
            CPU variant	: 0x3
            CPU part	: 0xd0c
            CPU revision	: 1

            processor	: 1
            CPU implementer	: 0x41
            CPU architecture: 8
            CPU variant	: 0x3
            CPU part	: 0xd0c
            CPU revision	: 1
            """;

    private static final String BIG_LITTLE = """
            processor	: 0
            CPU implementer	: 0x41
            CPU part	: 0xd05

            processor	: 4
            CPU implementer	: 0x41
            CPU part	: 0xd0b
            """;

    private static final String ROSETTA = """
            processor	: 0
            vendor_id	: VirtualApple
            cpu family	: 6
            model		: 142
            model name	: VirtualApple @ 2.50GHz
            """;

    @Test
    void readsX86() {
        assertEquals(new CpuIdentity("x86 GenuineIntel 6 106 6", "Intel(R) Xeon(R) Platinum 8375C CPU @ 2.90GHz"),
                CpuIdentity.fromCpuinfo(INTEL, "amd64"));
    }

    @Test
    void readsArmCores() {
        assertEquals(new CpuIdentity("arm 0x41:0xd0c", ""), CpuIdentity.fromCpuinfo(NEOVERSE_N1, "aarch64"));
        assertEquals(new CpuIdentity("arm 0x41:0xd05,0x41:0xd0b", ""), CpuIdentity.fromCpuinfo(BIG_LITTLE, "aarch64"));
    }

    @Test
    void recognisesTranslation() {
        assertEquals("translated", CpuIdentity.fromCpuinfo(ROSETTA, "amd64").id());
        // An x86-64 JVM on an Arm kernel: qemu or Rosetta, whose /proc/cpuinfo is the host's.
        assertEquals("translated", CpuIdentity.fromCpuinfo(NEOVERSE_N1, "amd64").id());
    }

    @Test
    void isEmptyWithoutAnIdentification() {
        assertEquals(CpuIdentity.UNKNOWN, CpuIdentity.fromCpuinfo("processor\t: 0\n", "riscv64"));
    }

    @Test
    void identifiesThisMachine() {
        String os = System.getProperty("os.name").toLowerCase(Locale.ROOT);
        CpuIdentity cpu = CpuIdentity.current();
        if (os.contains("linux")) {
            assertFalse(cpu.id().isEmpty(), cpu.toString());
        } else if (os.contains("mac")) {
            assertFalse(cpu.name().isEmpty(), cpu.toString());
        }
    }
}
