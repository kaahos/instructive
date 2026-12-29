package instructive.analyse;

import instructive.analyse.CardMarkModel.Operation;
import instructive.disassemble.Instruction;
import java.util.BitSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * What {@link CardMarkRule} and {@link G1PostBarrierRule} both work from, built once per
 * method and card model: each instruction's {@link CardMarkModel} operation, and the roots
 * traced in each region (a loop body or cycle of {@link MethodGraphs}), kept for every
 * barrier in it. Both rules trace the same stores' address roots; each tracing its own was
 * most of their cost.
 */
final class CardRegions {

    private final DependencyGraph graph;
    // By index; null for an instruction that is none of the model's operations.
    private final Operation[] described;
    // By region, which is one of MethodGraphs' loop bodies or cycles: keyed by identity.
    private final Map<BitSet, CardRoots> roots = new IdentityHashMap<>();

    CardRegions(MethodGraphs graphs, CardMarkModel model) {
        this.graph = graphs.dependencies();
        List<Instruction> code = graphs.code();
        this.described = new Operation[code.size()];
        for (int i = 0; i < described.length; i++) {
            described[i] = model.describe(code.get(i)).orElse(null);
        }
    }

    /** Each instruction's operation, by index, null if none. Shared: not to be changed. */
    Operation[] described() {
        return described;
    }

    /** The roots traced in {@code region}, one of the method's loop bodies or cycles. */
    CardRoots roots(BitSet region) {
        return roots.computeIfAbsent(region, body -> new CardRoots(graph, described, body));
    }
}
