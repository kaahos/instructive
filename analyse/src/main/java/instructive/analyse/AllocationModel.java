package instructive.analyse;

import instructive.analyse.aarch64.Aarch64AllocationModel;
import instructive.analyse.x86.X86AllocationModel;
import instructive.disassemble.Instruction;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * The instructions of one architecture that make up C2's inline allocation, as
 * {@link AllocationInLoopRule} needs to know them. C2 allocates from the thread's TLAB
 * by bumping a pointer held in the current thread: it loads the TLAB's top from the
 * thread, adds the object's size, compares the result with the TLAB's end (another field
 * of the thread), and if it fits, stores it back as the new top. The thread is in a
 * register of its own ({@code x28} on AArch64, {@code r15} on x86-64), so these are
 * accesses at fixed offsets from it. Registers are named canonically, as the
 * architecture's {@link instructive.disassemble.RegisterModel} names them.
 */
public interface AllocationModel {

    /** What an instruction contributes to an allocation. */
    sealed interface Operation permits ThreadLoad, ThreadStore, Bump, Move, Compare {}

    /**
     * Loads a field of the current thread into a register.
     *
     * @param offset the field's offset from the thread register
     */
    record ThreadLoad(long offset) implements Operation {}

    /**
     * Stores a register to a field of the current thread.
     *
     * @param offset the field's offset from the thread register
     * @param source the register stored, by canonical name
     */
    record ThreadStore(long offset, String source) implements Operation {}

    /**
     * Adds a size to a pointer: one of {@code sources} is the pointer.
     *
     * @param sources the registers read, by canonical name
     * @param size    the constant added, or empty if it's a register's value (an array
     *                whose size is computed)
     */
    record Bump(List<String> sources, OptionalLong size) implements Operation {
        public Bump {
            sources = List.copyOf(sources);
        }
    }

    /** Copies a register to another unchanged. */
    record Move(String source) implements Operation {}

    /**
     * Compares registers with each other, or a register with a field of the current
     * thread in memory.
     *
     * @param registers   the registers compared, by canonical name
     * @param threadField the offset of the thread field compared with, if one is
     */
    record Compare(List<String> registers, OptionalLong threadField) implements Operation {
        public Compare {
            registers = List.copyOf(registers);
        }
    }

    /** What {@code instruction} contributes to an allocation, or empty if nothing. */
    Optional<Operation> describe(Instruction instruction);

    /** The model for an {@code os.arch} value, if there is one. */
    static Optional<AllocationModel> forArchitecture(String arch) {
        return switch (arch.toLowerCase(Locale.ROOT)) {
            case "aarch64", "arm64" -> Optional.of(new Aarch64AllocationModel());
            case "amd64", "x86_64" -> Optional.of(new X86AllocationModel());
            default -> Optional.empty();
        };
    }
}
