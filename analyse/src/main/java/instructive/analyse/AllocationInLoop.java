package instructive.analyse;

import instructive.disassemble.Instruction;
import java.util.List;
import java.util.OptionalLong;

/**
 * A hot loop that allocates on the heap: C2's inline TLAB allocation is in the loop, so
 * each time that path runs, the loop takes memory from the thread's TLAB, initialises an
 * object in it, and leaves the garbage collector more to do. Autoboxing ({@code Integer},
 * {@code Long} stored into an array or collection) and arrays or objects created per
 * element compile to this. The collector's work runs elsewhere, mostly in other threads,
 * so the loop's samples don't include it.
 *
 * @param header       the address of the loop's first instruction
 * @param instructions the loop's instructions, in address order
 * @param samples      the samples taken on them
 * @param allocations  the allocations in the loop, in address order
 */
public record AllocationInLoop(long header, List<Instruction> instructions, long samples, List<Allocation> allocations) {

    /**
     * One inline allocation.
     *
     * @param store          the store of the TLAB's new top
     * @param bump           the add of the object's size to the TLAB's top
     * @param fastPath       the TLAB bump, in address order: the loads of the TLAB's top
     *                       and end, the add of the size and any moves, the compare, and
     *                       the store of the new top. In a rotated loop the store can come
     *                       first, at the loop's header.
     * @param initialisation the stores into the new object: its header, its class and
     *                       its fields, in address order
     * @param size           the object's size in bytes, or empty if it is computed (an
     *                       array of a length known only at run time)
     * @param samples        the samples on the fast path and the initialisation, and on
     *                       the instruction after each, counted once
     */
    public record Allocation(
            Instruction store, Instruction bump, List<Instruction> fastPath, List<Instruction> initialisation,
            OptionalLong size, long samples) {
        public Allocation {
            fastPath = List.copyOf(fastPath);
            initialisation = List.copyOf(initialisation);
        }
    }

    public AllocationInLoop {
        instructions = List.copyOf(instructions);
        allocations = List.copyOf(allocations);
    }

    /** The samples on every allocation in the loop. */
    public long allocationSamples() {
        return allocations.stream().mapToLong(Allocation::samples).sum();
    }
}
