package instructive.analyse;

import instructive.analyse.CardMarkModel.Operation;
import instructive.disassemble.Instruction;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What {@link CardMarkRule} and {@link G1PostBarrierRule} both work from, built once per
 * method and card model: each instruction's {@link CardMarkModel} operation, and the roots
 * traced in each region (a loop body or cycle of {@link MethodGraphs}), kept for every
 * barrier in it. Both rules trace the same stores' address roots; each tracing its own was
 * most of their cost.
 */
final class CardRegions {

    private final DependencyGraph graph;
    private final List<Optional<Operation>> described;
    // By region, which is one of MethodGraphs' loop bodies or cycles: keyed by identity.
    private final Map<BitSet, CardRoots> roots = new IdentityHashMap<>();

    CardRegions(MethodGraphs graphs, CardMarkModel model) {
        this.graph = graphs.dependencies();
        List<Instruction> code = graphs.code();
        List<Optional<Operation>> operations = new ArrayList<>(code.size());
        for (Instruction instruction : code) {
            operations.add(model.describe(instruction));
        }
        this.described = List.copyOf(operations);
    }

    /** Each instruction's operation, by index. */
    List<Optional<Operation>> described() {
        return described;
    }

    /** The roots traced in {@code region}, one of the method's loop bodies or cycles. */
    CardRoots roots(BitSet region) {
        return roots.computeIfAbsent(region, body -> new CardRoots(graph, described, body));
    }
}
