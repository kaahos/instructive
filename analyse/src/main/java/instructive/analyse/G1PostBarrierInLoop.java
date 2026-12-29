package instructive.analyse;

import instructive.disassemble.Instruction;
import instructive.disassemble.Operand;
import java.util.List;

/**
 * A hot loop whose reference stores run G1's post-barrier often enough that the barrier
 * has a large share of the loop's samples. After each reference store, G1 checks whether
 * the store crosses regions (the address and the new value, XORed, shifted by the region
 * size) and the new value isn't null, then whether the card is young; a store from an old
 * object to a young one passes those checks every time, and pays for a StoreLoad fence
 * ({@code dmb ish}, {@code lock add} on the stack), a reload of the card and, when the
 * card isn't already dirty, dirtying it and queueing it for refinement.
 *
 * @param header         the address of the loop's first instruction
 * @param instructions   the loop's instructions, in address order
 * @param samples        the samples taken on them
 * @param barrierSamples the samples on the barriers past their region filters, and on the
 *                       instruction after each of those, each instruction counted once
 * @param barriers       the post-barriers in the loop, in address order of their reference
 *                       stores
 */
public record G1PostBarrierInLoop(
        long header, List<Instruction> instructions, long samples, long barrierSamples, List<Barrier> barriers) {

    /**
     * One post-barrier.
     *
     * @param referenceStore the store of a reference the barrier follows
     * @param regionCheck    the XOR of the store's address and the new value: whether the
     *                       store crosses regions
     * @param regionShift    the shift of that XOR by the region size
     * @param cardIndex      the shift of the store's address: the card's index
     * @param youngCheck     the load or compare of the card against G1's young value, 2
     * @param instructions   the barrier's instructions in address order: everything that
     *                       uses the region check's and the card index's results, and the
     *                       fences in their blocks
     * @param samples        the samples on what a store crossing regions runs past the
     *                       region filter (the card index, what uses it, and the fences),
     *                       and on the instruction after each, counted once
     */
    public record Barrier(
            Instruction referenceStore, Instruction regionCheck, Instruction regionShift, Instruction cardIndex,
            Instruction youngCheck, List<Instruction> instructions, long samples) {
        public Barrier {
            instructions = List.copyOf(instructions);
        }

        /** The region size the barrier was compiled for, in bytes: 2 to the region shift. */
        public long regionSize() {
            if (regionShift.hasOperandList() && regionShift.operandCount() > 0
                    && regionShift.operand(regionShift.operandCount() - 1) instanceof Operand.Immediate shift) {
                return 1L << shift.value();
            }
            throw new IllegalStateException("no shift amount: " + regionShift.text());
        }
    }

    public G1PostBarrierInLoop {
        instructions = List.copyOf(instructions);
        barriers = List.copyOf(barriers);
    }

    /** {@link #barrierSamples()} as a share of {@link #samples()}, or 0 without samples. */
    public double barrierShare() {
        return samples == 0 ? 0 : (double) barrierSamples() / samples;
    }
}
