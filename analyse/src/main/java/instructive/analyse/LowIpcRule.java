package instructive.analyse;

import instructive.disassemble.Instruction;
import instructive.disassemble.RegisterModel;
import java.util.List;
import java.util.Optional;
import java.util.function.ToLongFunction;

/**
 * Finds methods whose hot code issues few instructions a cycle on a model of the core.
 * The region is the one {@code gantt} draws by default ({@link IssueSchedule#ofHottestRegion}):
 * one iteration of the hottest innermost loop, or the method from its entry if no loop has
 * samples. Its {@linkplain IssueSchedule#inferredIpc() inferred IPC} is a range, one per
 * path the samples say is taken, each that path's instructions over the cycles an iteration
 * takes with iterations overlapped, and the region is reported when even the highest is
 * below {@link #DEFAULT_MAXIMUM_IPC}.
 *
 * <p>A core that dispatches 4 or more instructions a cycle and issues fewer than 2 of them
 * is waiting: for a chain of dependent instructions, a slow instruction, or a unit several
 * instructions need. The model knows nothing of memory (every load hits the first-level
 * cache) or mispredictions, so measured IPC is lower still; a low inferred IPC is a cost
 * of the instructions alone, which better code could avoid.
 */
public final class LowIpcRule {
    /** Regions issuing fewer instructions a cycle than this are reported. */
    public static final double DEFAULT_MAXIMUM_IPC = 2.0;

    private final InstructionCosts costs;
    private final BranchModel branches;
    private final double maximumIpc;

    public LowIpcRule(InstructionCosts costs, BranchModel branches) {
        this(costs, branches, DEFAULT_MAXIMUM_IPC);
    }

    /** @param maximumIpc regions with an inferred IPC below this are reported */
    public LowIpcRule(InstructionCosts costs, BranchModel branches, double maximumIpc) {
        this.costs = costs;
        this.branches = branches;
        this.maximumIpc = maximumIpc;
    }

    /**
     * The method's hot region, if its inferred IPC is below the threshold on every path the
     * samples say is taken: at most one finding.
     */
    public List<InferredIpc> apply(List<Instruction> code, RegisterModel registers, ToLongFunction<Instruction> samples) {
        return infer(code, registers, samples).filter(found -> found.maximumIpc() < maximumIpc).stream().toList();
    }

    /** The inferred IPC of the method's hot region, whatever it is; empty for no code. */
    public Optional<InferredIpc> infer(List<Instruction> code, RegisterModel registers,
            ToLongFunction<Instruction> samples) {
        if (code.isEmpty()) {
            return Optional.empty();
        }
        ControlFlowGraph controlFlow = ControlFlowGraph.of(code);
        long[] counts = new long[code.size()];
        for (int i = 0; i < counts.length; i++) {
            counts[i] = samples.applyAsLong(code.get(i));
        }
        return IssueSchedule.ofHottestRegion(controlFlow, registers, branches, costs, counts).inferredIpc();
    }
}
