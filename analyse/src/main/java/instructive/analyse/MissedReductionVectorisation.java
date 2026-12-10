package instructive.analyse;

import instructive.disassemble.Instruction;
import java.util.List;

/**
 * A hot loop that reduces elements into one value with scalar instructions where vector
 * instructions could: it was unrolled, and each iteration combines several adjacent
 * elements, each computed the same way, into one accumulator, one after another
 * ({@code sum += s.charAt(i)}, 16 times per iteration). Each step needs the one before,
 * so the iteration takes as long as the chain of them. The operation is associative and
 * commutative, so the elements could be combined in vector lanes, or in several scalar
 * accumulators, and the lanes combined once after the loop.
 *
 * @param header           the address of the loop's first instruction
 * @param instructions     the loop's instructions, in address order
 * @param samples          the samples taken on them
 * @param operation        the operation combining the elements, with its width, as the
 *                         {@link VectorisationModel} names it: {@code add w}, {@code add d}
 * @param carriedRegister  the register carrying the accumulator from one iteration to the next
 * @param reductions       the instructions applying the operation, in the order of the chain:
 *                         each combines the accumulator so far with one element
 * @param elements         each element's instructions (its loads and the operations before
 *                         the reduction, with any moves, spills and reloads between them),
 *                         in address order, one list per element, in the order of the
 *                         elements in memory
 * @param elementOperations the first element's operations between its loads and the
 *                         reduction, empty if the elements are combined as loaded
 * @param elementSize      the size in bytes of the elements loaded
 */
public record MissedReductionVectorisation(
        long header, List<Instruction> instructions, long samples, String operation, String carriedRegister,
        List<Instruction> reductions, List<List<Instruction>> elements, List<Instruction> elementOperations,
        int elementSize) {

    public MissedReductionVectorisation {
        instructions = List.copyOf(instructions);
        reductions = List.copyOf(reductions);
        elements = elements.stream().map(List::copyOf).toList();
        elementOperations = List.copyOf(elementOperations);
    }

    /** How many elements each iteration reduces, one after another. */
    public int lanes() {
        return reductions.size();
    }
}
