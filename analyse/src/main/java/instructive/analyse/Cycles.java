package instructive.analyse;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * Cycles in a control flow graph that may not be natural loops: entered at more than one
 * place, as when C2 enters a rotated loop in its middle and the graph also lets an
 * uncommon trap's call fall through into it (calls are assumed to return).
 */
final class Cycles {

    private Cycles() {}

    // The control flow graph's strongly connected components with a cycle, as sets of
    // instruction indexes (Tarjan's algorithm, iteratively).
    static List<Set<Integer>> of(ControlFlowGraph controlFlow) {
        List<ControlFlowGraph.BasicBlock> blocks = controlFlow.blocks();
        int n = blocks.size();
        int[] index = new int[n];
        int[] low = new int[n];
        boolean[] onStack = new boolean[n];
        Arrays.fill(index, -1);
        ArrayDeque<Integer> stack = new ArrayDeque<>();
        List<Set<Integer>> cycles = new ArrayList<>();
        int counter = 0;
        for (int root = 0; root < n; root++) {
            if (index[root] >= 0) {
                continue;
            }
            ArrayDeque<int[]> work = new ArrayDeque<>();
            work.push(new int[] {root, 0});
            index[root] = low[root] = counter++;
            stack.push(root);
            onStack[root] = true;
            while (!work.isEmpty()) {
                int[] frame = work.peek();
                int block = frame[0];
                List<Integer> successors = blocks.get(block).successors();
                if (frame[1] < successors.size()) {
                    int successor = successors.get(frame[1]++);
                    if (index[successor] < 0) {
                        index[successor] = low[successor] = counter++;
                        stack.push(successor);
                        onStack[successor] = true;
                        work.push(new int[] {successor, 0});
                    } else if (onStack[successor]) {
                        low[block] = Math.min(low[block], index[successor]);
                    }
                    continue;
                }
                work.pop();
                if (!work.isEmpty()) {
                    int parent = work.peek()[0];
                    low[parent] = Math.min(low[parent], low[block]);
                }
                if (low[block] == index[block]) {
                    List<Integer> component = new ArrayList<>();
                    int member;
                    do {
                        member = stack.pop();
                        onStack[member] = false;
                        component.add(member);
                    } while (member != block);
                    boolean cyclic = component.size() > 1 || blocks.get(block).successors().contains(block);
                    if (cyclic) {
                        Set<Integer> instructions = new TreeSet<>();
                        for (int b : component) {
                            for (int i = blocks.get(b).start(); i < blocks.get(b).end(); i++) {
                                instructions.add(i);
                            }
                        }
                        cycles.add(instructions);
                    }
                }
            }
        }
        return cycles;
    }

    // The address of a cycle's entry: its first block, by address, entered from outside it.
    static long entry(ControlFlowGraph controlFlow, Set<Integer> cycle) {
        for (int i : cycle) {
            ControlFlowGraph.BasicBlock block = controlFlow.blocks().get(controlFlow.blockOf(i));
            if (block.start() == i && block.predecessors().stream()
                    .anyMatch(predecessor -> !cycle.contains(controlFlow.blocks().get(predecessor).start()))) {
                return controlFlow.instructions().get(i).address();
            }
        }
        return controlFlow.instructions().get(cycle.iterator().next()).address();
    }

}
