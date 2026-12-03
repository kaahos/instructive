package instructive.recording;

import java.util.List;
import java.util.Objects;

/**
 * Where a recording was made: the HEADER section. The JVM, the OS and the VM flags that
 * shape the code C2 emits, so the tools can interpret machine code recorded elsewhere.
 *
 * @param createdNanos when the recording started, in nanoseconds since the epoch
 * @param osName {@code os.name}
 * @param osVersion {@code os.version}
 * @param osArch {@code os.arch}
 * @param libc the C library and its version where known ({@code glibc 2.35},
 *     {@code musl}), or empty
 * @param cpuCount available processors
 * @param vmName {@code java.vm.name}
 * @param vmVendor {@code java.vm.vendor}
 * @param vmVersion {@code java.vm.version}, the full build
 * @param javaFeatureVersion 17, 21, 25...
 * @param gc the collector in use: {@code G1}, {@code Parallel}, {@code Serial}, {@code Z},
 *     {@code Shenandoah}, {@code Epsilon}, or empty if unknown
 * @param maxHeap the maximum heap size in bytes
 * @param instructionSizeShift log2 of instruction alignment: 2 on AArch64, 0 on x86-64.
 *     Counter offsets are written in units of {@code 1 << instructionSizeShift} bytes
 * @param flags VM flags as names and values, in the order written
 */
public record Environment(
        long createdNanos,
        String osName,
        String osVersion,
        String osArch,
        String libc,
        int cpuCount,
        String vmName,
        String vmVendor,
        String vmVersion,
        int javaFeatureVersion,
        String gc,
        long maxHeap,
        int instructionSizeShift,
        List<VmFlag> flags) {

    public Environment {
        Objects.requireNonNull(osName, "osName");
        Objects.requireNonNull(osVersion, "osVersion");
        Objects.requireNonNull(osArch, "osArch");
        Objects.requireNonNull(libc, "libc");
        Objects.requireNonNull(vmName, "vmName");
        Objects.requireNonNull(vmVendor, "vmVendor");
        Objects.requireNonNull(vmVersion, "vmVersion");
        Objects.requireNonNull(gc, "gc");
        if (instructionSizeShift < 0 || instructionSizeShift > 3) {
            throw new IllegalArgumentException("instruction size shift out of range: " + instructionSizeShift);
        }
        flags = List.copyOf(flags);
    }

    /** A VM flag's name and value, as {@code HotSpotDiagnosticMXBean} prints them. */
    public record VmFlag(String name, String value) {
        public VmFlag {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(value, "value");
        }
    }

    /** The value of the flag called {@code name}, or null if it wasn't recorded. */
    public String flag(String name) {
        for (VmFlag flag : flags) {
            if (flag.name().equals(name)) {
                return flag.value();
            }
        }
        return null;
    }
}
