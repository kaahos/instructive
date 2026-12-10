package instructive.analyse;

import instructive.disassemble.Instruction;
import java.util.List;
import java.util.Optional;

/**
 * A hot loop that stores references, each store followed by the Serial or Parallel
 * collector's card-marking barrier: a byte written to the card table for the card the
 * stored-into object is in. The barrier adds a store per reference store, and the card
 * table is shared: one 64- or 128-byte cache line of it covers 32 or 64 KiB of heap, so
 * threads storing into objects near each other write the same line, which can move
 * between their cores; how much that costs depends on the machine. {@code -XX:+UseCondCardMark} checks a card before dirtying it, so a card
 * that is already dirty is only read; that costs a load and a branch per store instead.
 *
 * @param header       the address of the loop's first instruction
 * @param instructions the loop's instructions, in address order
 * @param samples      the samples taken on them
 * @param marks        the card marks in the loop, in address order of their card stores
 */
public record CardMarkInLoop(long header, List<Instruction> instructions, long samples, List<CardMark> marks) {

    /**
     * One card mark.
     *
     * @param referenceStore the store of a reference that the card mark follows
     * @param index          the shift of the stored-into address: the card's index
     * @param check          the load of the card before dirtying it, with
     *                       {@code -XX:+UseCondCardMark}
     * @param dirty          the store of a zero byte to the card
     * @param barrier        the barrier's instructions in address order: the shift, any
     *                       add of the table's base, the check, the store
     * @param samples        the samples on the barrier's instructions and on the
     *                       instruction after each, counted once. A contended card
     *                       store's stall is mostly sampled further on, so this
     *                       understates what a contended barrier costs.
     */
    public record CardMark(
            Instruction referenceStore, Instruction index, Optional<Instruction> check, Instruction dirty,
            List<Instruction> barrier, long samples) {
        public CardMark {
            barrier = List.copyOf(barrier);
        }

        /** Whether the card is checked before it is dirtied ({@code -XX:+UseCondCardMark}). */
        public boolean conditional() {
            return check.isPresent();
        }
    }

    public CardMarkInLoop {
        instructions = List.copyOf(instructions);
        marks = List.copyOf(marks);
    }

    /** The samples on every card mark in the loop. */
    public long barrierSamples() {
        return marks.stream().mapToLong(CardMark::samples).sum();
    }

    /** {@link #barrierSamples()} as a share of {@link #samples()}, or 0 without samples. */
    public double barrierShare() {
        return samples == 0 ? 0 : (double) barrierSamples() / samples;
    }
}
