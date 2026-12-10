package instructive.analyse;

import instructive.disassemble.Instruction;
import java.util.List;

/**
 * Instructions in a hot loop (or in a method's hot code outside loops) that cost far more
 * than those around them: high latency, or not pipelined, on the microarchitecture the
 * profile was taken on. Where samples pile up on such an instruction, the few after it
 * (where samples taken while it executes land) and the instructions waiting for its result,
 * it is the bottleneck.
 *
 * <p>The bounds say what kind: a loop runs no faster than its longest loop-carried cycle
 * ({@link #recurrenceLatency()}), than its busiest execution unit can serve it
 * ({@link #unitCycles()}), or than the core can dispatch its micro-ops
 * ({@link #dispatchCycles()}). A slow instruction on the carried cycle makes the loop
 * latency-bound; one of low throughput makes it throughput-bound on its unit. They are
 * LLVM's model of the core, summed along the path an iteration takes through the loop's
 * branches (the arm with most expected latency, weighted by its samples), and ignore cache
 * misses, so they are estimates, not predictions.
 *
 * @param header            the address of the loop's first instruction, or -1 for code
 *                          outside loops
 * @param samples           the samples on the loop's (or the code's) instructions
 * @param instructions      the slow instructions, those with most samples first
 * @param slowSamples       the samples on the slow instructions, the few instructions
 *                          after each and those that use their results, each counted once
 * @param recurrenceLatency cycles of the longest loop-carried cycle, 0 if none or outside
 *                          loops
 * @param recurrenceRegister the register that cycle carries, or empty
 * @param unitCycles        cycles per iteration the busiest execution unit is in use
 * @param busiestUnit       that unit, as LLVM's model names it
 * @param dispatchCycles    micro-ops per iteration over the dispatch width
 */
public record SlowInstructions(long header, long samples, List<Slow> instructions, long slowSamples,
        int recurrenceLatency, String recurrenceRegister, double unitCycles, String busiestUnit,
        double dispatchCycles) {

    public SlowInstructions {
        instructions = List.copyOf(instructions);
    }

    /**
     * One slow instruction.
     *
     * @param instruction  the instruction
     * @param cost         its cost on the microarchitecture
     * @param latency      its latency excluding a folded load's (x86's {@code div r, [m]}), whose
     *                     cost depends on the cache
     * @param onRecurrence whether it is on the loop's longest carried cycle: in a loop, a
     *                     slow instruction that isn't is one whose throughput is low
     * @param samples      the samples on it, the few instructions after it and its users,
     *                     each counted once
     */
    public record Slow(Instruction instruction, InstructionCosts.Cost cost, int latency, boolean onRecurrence,
            long samples) {

        /**
         * Whether its throughput is low: at most one every {@link
         * SlowInstructionRule#MINIMUM_RECIPROCAL_THROUGHPUT} cycles, because it isn't
         * pipelined (division) or its micro-ops compete for one port ({@code phaddd}).
         */
        public boolean lowThroughput() {
            return cost.reciprocalThroughput() >= SlowInstructionRule.MINIMUM_RECIPROCAL_THROUGHPUT;
        }
    }

    /** Whether the instructions are in a loop. */
    public boolean inLoop() {
        return header >= 0;
    }

    /** The largest of the bounds, in cycles per iteration. */
    public double boundCycles() {
        return Math.max(recurrenceLatency, Math.max(unitCycles, dispatchCycles));
    }

    /** {@link #slowSamples()} as a share of {@link #samples()}, or 0 without samples. */
    public double share() {
        return samples == 0 ? 0 : (double) slowSamples / samples;
    }
}
