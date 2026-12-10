package instructive.analyse;

import instructive.disassemble.Instruction;
import instructive.disassemble.InstructionKind;
import instructive.disassemble.RegisterModel;
import instructive.disassemble.RegisterUsage;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * When each instruction of a region (one iteration of a loop, or the method from its
 * entry) could start, in whole cycles, on a simple model of a core: what a Gantt chart of
 * the region draws.
 *
 * <p>The region is walked from its entry along forward edges (retreating edges are
 * back-edges, drawn as arrows to the row they return to). Where a block branches to two
 * or more blocks inside the region, the walk forks: each arm continues with its own copy
 * of the schedule, so the code after the arms join appears once per arm. An arm whose own
 * instructions (the blocks reachable from it but from no sibling) have no samples while a
 * sibling's have some is {@linkplain Arm#greyed() greyed}: the samples say it wasn't
 * taken. A region with more than {@link #MAXIMUM_PATHS} paths follows only the arm with
 * most samples at forks where expanding them all would exceed it.
 *
 * <p>Instructions dispatch in order, as many a cycle as the core's dispatch width has
 * micro-ops for, and each starts at its dispatch or later: once the registers it reads
 * are ready (its writer's bar has ended) and its kind's throughput allows
 * (instructions of one mnemonic and cost start {@code 1 / rtput} a cycle: three in a cycle at 0.33,
 * one every three cycles at 3, so unrolled copies of an instruction are staggered by its
 * reciprocal throughput). So no bar overlaps the bar of an instruction it reads a register
 * from; a result is ready when its bar ends, so a latency of 0 counts as 1. An instruction
 * that loads and also reads registers other than its address (x86 folds loads into
 * arithmetic: {@code vpmulld zmm0, zmm0, zmmword ptr [...]}) is split: its load, which waits
 * only for the address registers, then its operation, which starts once the load is done and
 * every register it reads is ready, with the rest of its latency. The load can run alongside
 * the producers of the other operands; the operation can't. Registers are renamed, as on any out-of-order core, so only
 * true dependencies wait, and the window is unbounded. Memory dependencies aren't modelled,
 * and flags only for a conditional branch, which waits for the instruction that set the
 * flags it tests ({@link BranchModel}). The loop control that closes an iteration (the back-edge's branch
 * and what only it uses: the compare, the induction variable's update) starts once the rest
 * of the iteration has finished, though a core runs it early, so each iteration's chart ends
 * with its branch.
 * Values carried round a loop are taken as ready when the iteration starts. Costs are
 * LLVM's ({@link InstructionCosts}); an instruction without one counts as 1 cycle.
 */
public final class IssueSchedule {
    /** The most paths a region is expanded into: beyond, forks follow their hottest arm only. */
    public static final int MAXIMUM_PATHS = 16;

    /** The most rows a schedule has, whatever the paths. */
    public static final int MAXIMUM_ROWS = 4000;

    private static final double EPSILON = 1e-6;

    /**
     * One instruction on one path.
     *
     * @param instruction the instruction's index in the method
     * @param block       its basic block
     * @param start       the cycle its operation starts in (after its load, if it is split)
     * @param latency     the instruction's latency in the model, load included; 1 if it
     *                    isn't costed
     * @param cycles      the bar's width: its latency, less a split load's, at least 1; its
     *                    result is ready when the bar ends
     * @param loadStart   the cycle a split instruction's load starts in, or -1 if it isn't
     *                    split
     * @param loadCycles  the split load's latency, 0 if it isn't split
     * @param lanes       the 64-bit elements its widest register holds: 1 for scalars, 2 for
     *                    128-bit vectors (xmm, {@code v.4s}, SVE's minimum), 4 for ymm, 8 for zmm
     * @param samples     the instruction's samples (the same on every path it is on)
     * @param cost        its cost, if the model has one
     * @param greyed      whether it is in an arm the samples say wasn't taken
     * @param exits       blocks outside the region it may branch to
     * @param previous    the row before it on its path, -1 for the first
     * @param dependencies the rows on its path that wrote the registers it reads (for a split
     *                     instruction, its operation's) and, for a conditional branch on the
     *                     flags, the row that set them; each once, in no particular order;
     *                     values carried round the loop or from before the region have none
     * @param addressDependencies for a split instruction, the rows that wrote its load's
     *                     address registers; empty otherwise
     */
    public record Row(int instruction, int block, int start, int latency, int cycles, int loadStart, int loadCycles,
            int lanes, long samples, Optional<InstructionCosts.Cost> cost, boolean greyed, List<Integer> exits,
            int previous, List<Integer> dependencies, List<Integer> addressDependencies) {
        public Row {
            exits = List.copyOf(exits);
            dependencies = List.copyOf(dependencies);
            addressDependencies = List.copyOf(addressDependencies);
        }

        /** This row started {@code cycles} later, its load too. */
        Row shifted(int cycles) {
            return new Row(instruction, block, start + cycles, latency, this.cycles, loadStart < 0 ? -1 : loadStart + cycles,
                    loadCycles, lanes, samples, cost, greyed, exits, previous, dependencies, addressDependencies);
        }

        /** The cycle its result is ready in: its bar's end. */
        public int end() {
            return start + cycles;
        }
    }

    /**
     * A run of rows of one basic block on one path: outlined in the chart.
     *
     * @param firstRow the first row, inclusive
     * @param lastRow  the last row, inclusive
     */
    public record BlockSpan(int block, int firstRow, int lastRow) {}

    /**
     * One arm of a branch: the rows of the path through it, to the end of the region.
     *
     * @param branch   the index of the branch instruction
     * @param target   the block the arm starts at
     * @param firstRow the arm's first row, inclusive
     * @param lastRow  its last row, inclusive
     * @param samples  the samples on the arm's own instructions, not on code shared with its
     *                 siblings
     * @param greyed   whether it has none while a sibling has some
     * @param depth    how many arms contain it
     */
    public record Arm(int branch, int target, int firstRow, int lastRow, long samples, boolean greyed, int depth) {}

    /**
     * A branch back to an earlier row of the same path: a loop's back-edge.
     *
     * @param fromRow the branch's row
     * @param toRow   the first row of the block it returns to
     */
    public record BackEdge(int fromRow, int toRow) {}

    /**
     * Where a fork followed only its hottest arm, because the region has too many paths.
     *
     * @param row     the branch's row
     * @param omitted the blocks of the arms not followed
     */
    public record Elision(int row, List<Integer> omitted) {
        public Elision {
            omitted = List.copyOf(omitted);
        }
    }

    private final ControlFlowGraph controlFlow;
    private final RegisterModel registers;
    private final BranchModel branches;
    private final InstructionCosts costs;
    private final long[] samples;
    private final BitSet region;
    private final int entry;
    private final List<Row> rows = new ArrayList<>();
    private final List<BlockSpan> spans = new ArrayList<>();
    private final List<Arm> arms = new ArrayList<>();
    private final List<BackEdge> backEdges = new ArrayList<>();
    private final List<Elision> elisions = new ArrayList<>();
    private final Optional<InstructionCosts.Cost>[] cost;
    private final long[] paths;
    private boolean truncated;

    @SuppressWarnings("unchecked")
    private IssueSchedule(ControlFlowGraph controlFlow, RegisterModel registers, BranchModel branches,
            InstructionCosts costs, long[] samples, BitSet region, int entry) {
        this.controlFlow = controlFlow;
        this.registers = registers;
        this.branches = branches;
        this.costs = costs;
        this.samples = samples;
        this.region = region;
        this.entry = entry;
        List<Instruction> code = controlFlow.instructions();
        cost = new Optional[code.size()];
        for (int i = 0; i < code.size(); i++) {
            cost[i] = costs.of(code.get(i));
        }
        paths = countPaths();
    }

    /** One iteration of loop {@code loop} (an index in {@link ControlFlowGraph#loops()}). */
    public static IssueSchedule ofLoop(ControlFlowGraph controlFlow, int loop, RegisterModel registers,
            BranchModel branches, InstructionCosts costs, long[] samples) {
        ControlFlowGraph.Loop l = controlFlow.loops().get(loop);
        return build(controlFlow, registers, branches, costs, samples, l.blocks(), l.header());
    }

    /** The method from its entry: loops are walked once, their back-edges drawn as arrows. */
    public static IssueSchedule ofMethod(ControlFlowGraph controlFlow, RegisterModel registers, BranchModel branches,
            InstructionCosts costs, long[] samples) {
        BitSet all = new BitSet();
        all.set(0, controlFlow.blocks().size());
        return build(controlFlow, registers, branches, costs, samples, all, 0);
    }

    /**
     * The index of the innermost loop with most samples, or -1 if no loop has any.
     */
    public static int hottestLoop(ControlFlowGraph controlFlow, long[] samples) {
        int best = -1;
        long bestSamples = 0;
        for (int loop = 0; loop < controlFlow.loops().size(); loop++) {
            ControlFlowGraph.Loop l = controlFlow.loops().get(loop);
            boolean innermost = true;
            for (int b = l.blocks().nextSetBit(0); b >= 0 && innermost; b = l.blocks().nextSetBit(b + 1)) {
                innermost = controlFlow.innermostLoop(b) == loop || controlFlow.innermostLoop(b) < 0;
            }
            long total = 0;
            for (int b = l.blocks().nextSetBit(0); b >= 0; b = l.blocks().nextSetBit(b + 1)) {
                ControlFlowGraph.BasicBlock block = controlFlow.blocks().get(b);
                for (int i = block.start(); i < block.end(); i++) {
                    total += samples[i];
                }
            }
            if (innermost && total > bestSamples) {
                best = loop;
                bestSamples = total;
            }
        }
        return best;
    }

    private static IssueSchedule build(ControlFlowGraph controlFlow, RegisterModel registers, BranchModel branches,
            InstructionCosts costs, long[] samples, BitSet region, int entry) {
        IssueSchedule schedule = new IssueSchedule(controlFlow, registers, branches, costs, samples, region, entry);
        if (!controlFlow.blocks().isEmpty()) {
            schedule.walk(entry, new State(), new HashMap<>(), MAXIMUM_PATHS, false, 0);
            for (BackEdge edge : schedule.backEdges) {
                schedule.closeIteration(edge);
            }
        }
        return schedule;
    }

    /**
     * Moves the loop control of the iteration a back-edge closes after the rest of it: the
     * branch, and the instructions of its block whose only uses in the iteration are the
     * branch's control (the compare, the induction variable's update), start once every other
     * instruction from the loop's first row has finished. Out of order they would run as soon
     * as they dispatch, but the branch is what ends the iteration.
     */
    private void closeIteration(BackEdge edge) {
        List<Integer> path = new ArrayList<>();
        for (int r = edge.fromRow(); r >= 0; r = rows.get(r).previous()) {
            path.add(0, r);
            if (r == edge.toRow()) {
                break;
            }
        }
        if (path.isEmpty() || path.get(0) != edge.toRow()) {
            return;
        }
        int latchBlock = rows.get(edge.fromRow()).block();
        Set<Integer> latch = new LinkedHashSet<>();
        for (int i = path.size() - 1; i >= 0 && rows.get(path.get(i)).block() == latchBlock; i--) {
            latch.add(path.get(i));
        }
        Set<Integer> control = new LinkedHashSet<>();
        control.add(edge.fromRow());
        boolean changed = true;
        while (changed) {
            changed = false;
            for (int candidate : latch) {
                if (control.contains(candidate)) {
                    continue;
                }
                boolean used = false;
                boolean onlyByControl = true;
                for (int r : path) {
                    Row row = rows.get(r);
                    if (row.dependencies().contains(candidate) || row.addressDependencies().contains(candidate)) {
                        used = true;
                        onlyByControl &= control.contains(r);
                    }
                }
                if (used && onlyByControl) {
                    control.add(candidate);
                    changed = true;
                }
            }
        }
        int bodyEnd = 0;
        for (int r : path) {
            if (!control.contains(r)) {
                bodyEnd = Math.max(bodyEnd, rows.get(r).end());
            }
        }
        for (int r : path) {
            if (!control.contains(r)) {
                continue;
            }
            Row row = rows.get(r);
            int start = Math.max(row.start(), bodyEnd);
            for (int producer : row.dependencies()) {
                start = Math.max(start, rows.get(producer).end());
            }
            while (!throughputAllows(path, r, start)) {
                start++;
            }
            int shift = start - row.start();
            rows.set(r, row.shifted(shift));
        }
    }

    // Whether row r can start at `start` beside the other rows of its kind on the path.
    private boolean throughputAllows(List<Integer> path, int r, int start) {
        Row row = rows.get(r);
        double reciprocal = row.cost().map(InstructionCosts.Cost::reciprocalThroughput).orElse(1.0);
        String kind = controlFlow.instructions().get(row.instruction()).mnemonic() + "/" + reciprocal;
        double share = Math.min(1, reciprocal);
        int span = Math.max(1, (int) Math.ceil(reciprocal - EPSILON));
        Map<Integer, Double> used = new HashMap<>();
        for (int other : path) {
            Row o = rows.get(other);
            if (other != r && (controlFlow.instructions().get(o.instruction()).mnemonic() + "/"
                    + o.cost().map(InstructionCosts.Cost::reciprocalThroughput).orElse(1.0)).equals(kind)) {
                for (int c = o.start(); c < o.start() + span; c++) {
                    used.merge(c, share, Double::sum);
                }
            }
        }
        return fits(used, start, span, share);
    }

    // The scheduling state of one path, copied at forks.
    private static final class State {
        final Map<String, Integer> ready = new HashMap<>();
        // The row on this path that last wrote each register, and the condition flags.
        final Map<String, Integer> writer = new HashMap<>();
        int flagWriter = -1;
        // Per kind of instruction, the share of each cycle its starts have used.
        final Map<String, Map<Integer, Double>> used = new HashMap<>();
        int lastRow = -1;
        int dispatchCycle;
        int dispatched;

        State copy() {
            State copy = new State();
            copy.ready.putAll(ready);
            copy.writer.putAll(writer);
            copy.flagWriter = flagWriter;
            used.forEach((kind, cycles) -> copy.used.put(kind, new HashMap<>(cycles)));
            copy.lastRow = lastRow;
            copy.dispatchCycle = dispatchCycle;
            copy.dispatched = dispatched;
            return copy;
        }
    }

    // Schedules the path from {@code block}; firstRows maps blocks already on the path to
    // their first row, for back-edges.
    private void walk(int block, State state, Map<Integer, Integer> firstRows, long budget, boolean greyed, int depth) {
        while (true) {
            if (rows.size() >= MAXIMUM_ROWS) {
                truncated = true;
                return;
            }
            ControlFlowGraph.BasicBlock current = controlFlow.blocks().get(block);
            int first = rows.size();
            firstRows.put(block, first);
            List<Integer> next = new ArrayList<>();
            List<Integer> exits = new ArrayList<>();
            List<Integer> back = new ArrayList<>();
            for (int successor : current.successors()) {
                if (!region.get(successor)) {
                    exits.add(successor);
                } else if (controlFlow.isRetreating(block, successor)) {
                    back.add(successor);
                } else {
                    next.add(successor);
                }
            }
            for (int i = current.start(); i < current.end(); i++) {
                schedule(i, block, state, greyed, i == current.end() - 1 ? exits : List.of());
            }
            int last = rows.size() - 1;
            if (last < first) {
                return;
            }
            spans.add(new BlockSpan(block, first, last));
            for (int target : back) {
                Integer to = firstRows.get(target);
                if (to != null) {
                    backEdges.add(new BackEdge(last, to));
                }
            }
            if (next.isEmpty()) {
                return;
            }
            if (next.size() == 1) {
                block = next.get(0);
                continue;
            }
            next.sort(Integer::compare);
            fork(current, next, state, firstRows, budget, greyed, depth, last);
            return;
        }
    }

    private void fork(ControlFlowGraph.BasicBlock branch, List<Integer> next, State state,
            Map<Integer, Integer> firstRows, long budget, boolean greyed, int depth, int branchRow) {
        List<BitSet> reached = new ArrayList<>();
        for (int successor : next) {
            reached.add(forwardReach(successor));
        }
        long[] armSamples = new long[next.size()];
        int[] armInstructions = new int[next.size()];
        long armPaths = 0;
        for (int s = 0; s < next.size(); s++) {
            BitSet own = (BitSet) reached.get(s).clone();
            for (int other = 0; other < next.size(); other++) {
                if (other != s) {
                    own.andNot(reached.get(other));
                }
            }
            for (int b = own.nextSetBit(0); b >= 0; b = own.nextSetBit(b + 1)) {
                ControlFlowGraph.BasicBlock block = controlFlow.blocks().get(b);
                for (int i = block.start(); i < block.end(); i++) {
                    armSamples[s] += samples[i];
                    armInstructions[s]++;
                }
            }
            armPaths = saturatingAdd(armPaths, paths[next.get(s)]);
        }
        boolean anySampled = false;
        for (long armSample : armSamples) {
            anySampled |= armSample > 0;
        }
        List<Integer> followed = new ArrayList<>();
        if (armPaths <= budget) {
            for (int s = 0; s < next.size(); s++) {
                followed.add(s);
            }
        } else {
            int hottest = 0;
            for (int s = 1; s < next.size(); s++) {
                if (armSamples[s] > armSamples[hottest]) {
                    hottest = s;
                }
            }
            followed.add(hottest);
            List<Integer> omitted = new ArrayList<>();
            for (int s = 0; s < next.size(); s++) {
                if (s != hottest) {
                    omitted.add(next.get(s));
                }
            }
            elisions.add(new Elision(branchRow, omitted));
        }
        for (int s : followed) {
            // Expanding every arm fits the budget, so each gets all its paths; a lone arm the rest.
            long armBudget = followed.size() == 1 ? budget : paths[next.get(s)];
            boolean armGreyed = greyed
                    || (anySampled && armSamples[s] == 0 && armInstructions[s] > 0 && followed.size() > 1);
            int firstRow = rows.size();
            walk(next.get(s), state.copy(), new HashMap<>(firstRows), armBudget, armGreyed, depth + 1);
            int lastRow = rows.size() - 1;
            if (followed.size() > 1 && lastRow >= firstRow) {
                arms.add(new Arm(branch.end() - 1, next.get(s), firstRow, lastRow, armSamples[s], armGreyed, depth));
            }
        }
    }

    private void schedule(int index, int block, State state, boolean greyed, List<Integer> exits) {
        Instruction instruction = controlFlow.instructions().get(index);
        Optional<InstructionCosts.Cost> c = cost[index];
        int latency = c.map(InstructionCosts.Cost::latency).orElse(1);
        double reciprocal = c.map(InstructionCosts.Cost::reciprocalThroughput).orElse(1.0);
        int microOps = Math.max(1, c.map(InstructionCosts.Cost::microOps).orElse(1));
        RegisterUsage usage = registers.usage(instruction);
        // Dispatch, in order, at most the dispatch width's micro-ops a cycle.
        int width = Math.max(1, costs.dispatchWidth());
        if (state.dispatched > 0 && state.dispatched + microOps > width) {
            state.dispatchCycle++;
            state.dispatched = 0;
        }
        state.dispatched += microOps;
        int start = state.dispatchCycle;
        int loadStart = -1;
        int loadCycles = 0;
        LinkedHashSet<Integer> dependencies = new LinkedHashSet<>();
        LinkedHashSet<Integer> addressDependencies = new LinkedHashSet<>();
        if (usage.known()) {
            boolean loads = c.map(InstructionCosts.Cost::mayLoad).orElse(false);
            Set<String> addresses = loads ? registers.addresses(instruction) : Set.of();
            boolean split = loads && latency > 1 && !addresses.isEmpty()
                    && usage.reads().stream().anyMatch(read -> !addresses.contains(read));
            if (split) {
                // The load waits for its address; the operation for the load and the rest.
                loadStart = start;
                for (String read : addresses) {
                    loadStart = Math.max(loadStart, state.ready.getOrDefault(read, 0));
                }
                loadCycles = Math.min(costs.loadLatency(), latency - 1);
                start = loadStart + loadCycles;
            }
            for (String read : usage.reads()) {
                start = Math.max(start, state.ready.getOrDefault(read, 0));
                Integer writer = state.writer.get(read);
                if (writer != null) {
                    (split && addresses.contains(read) ? addressDependencies : dependencies).add(writer);
                }
            }
        } else {
            for (int ready : state.ready.values()) {
                start = Math.max(start, ready);
            }
        }
        // A conditional branch on the flags waits for the instruction that set them.
        if (instruction.kind() == InstructionKind.CONDITIONAL_BRANCH && !branches.testsRegister(instruction)
                && state.flagWriter >= 0) {
            dependencies.add(state.flagWriter);
            start = Math.max(start, rows.get(state.flagWriter).end());
        }
        // Throughput: an instruction takes rtput of a cycle (at most 1 per cycle), for
        // ceil(rtput) cycles.
        // Forms of one mnemonic can cost differently (add with a shift): a kind is both.
        Map<Integer, Double> used = state.used.computeIfAbsent(instruction.mnemonic() + "/" + reciprocal,
                kind -> new HashMap<>());
        double share = Math.min(1, reciprocal);
        int span = Math.max(1, (int) Math.ceil(reciprocal - EPSILON));
        while (!fits(used, start, span, share)) {
            start++;
        }
        for (int cycle = start; cycle < start + span; cycle++) {
            used.merge(cycle, share, Double::sum);
        }
        int cycles = Math.max(1, latency - loadCycles);
        for (String write : usage.writes()) {
            state.ready.put(write, start + cycles);
        }
        rows.add(new Row(index, block, start, latency, cycles, loadStart, loadCycles, lanes(instruction),
                samples[index], c, greyed, exits, state.lastRow, List.copyOf(dependencies),
                List.copyOf(addressDependencies)));
        state.lastRow = rows.size() - 1;
        for (String write : usage.writes()) {
            state.writer.put(write, state.lastRow);
        }
        if (branches.setsFlags(instruction)) {
            state.flagWriter = state.lastRow;
        }
    }

    private static boolean fits(Map<Integer, Double> used, int start, int span, double share) {
        for (int c = start; c < start + span; c++) {
            if (used.getOrDefault(c, 0.0) + share > 1 + EPSILON) {
                return false;
            }
        }
        return true;
    }

    private static final Pattern AARCH64_FULL_VECTOR = Pattern.compile("\\bv\\d+\\.(16b|8h|4s|2d)\\b|\\bq\\d+\\b");
    private static final Pattern SVE = Pattern.compile("\\bz\\d+\\b|\\bz\\d+\\.[bhsdq]\\b");

    /**
     * The 64-bit elements an instruction's widest register holds: 8 for zmm, 4 for ymm, 2
     * for xmm and 128-bit AArch64 vectors (and SVE's, whose length isn't recorded: 128 bits
     * at least), 1 for everything scalar, including scalar SSE ({@code addsd xmm0, xmm1}).
     */
    public static int lanes(Instruction instruction) {
        String operands = instruction.operands().toLowerCase(Locale.ROOT);
        String mnemonic = instruction.mnemonic().toLowerCase(Locale.ROOT);
        if (operands.contains("zmm")) {
            return 8;
        }
        if (operands.contains("ymm")) {
            return 4;
        }
        if (operands.contains("xmm")) {
            boolean scalar = mnemonic.endsWith("ss") || mnemonic.endsWith("sd") || mnemonic.equals("movq")
                    || mnemonic.equals("movd") || mnemonic.equals("vmovq") || mnemonic.equals("vmovd")
                    || mnemonic.startsWith("cvtsi2") || mnemonic.startsWith("vcvtsi2")
                    || mnemonic.startsWith("cvtts") || mnemonic.startsWith("cvts");
            return scalar && !operands.contains("xmmword") ? 1 : 2;
        }
        if (SVE.matcher(operands).find() || AARCH64_FULL_VECTOR.matcher(operands).find()) {
            return 2;
        }
        return 1;
    }

    // Paths from each block to the region's end, along forward edges, saturating.
    private long[] countPaths() {
        int[] order = controlFlow.reversePostorder();
        long[] count = new long[controlFlow.blocks().size()];
        for (int i = order.length - 1; i >= 0; i--) {
            int block = order[i];
            if (!region.get(block)) {
                continue;
            }
            long total = 0;
            for (int successor : controlFlow.blocks().get(block).successors()) {
                if (region.get(successor) && !controlFlow.isRetreating(block, successor)) {
                    total = saturatingAdd(total, count[successor]);
                }
            }
            count[block] = Math.max(1, total);
        }
        return count;
    }

    private static long saturatingAdd(long a, long b) {
        long sum = a + b;
        return sum < 0 ? Long.MAX_VALUE : sum;
    }

    private BitSet forwardReach(int from) {
        BitSet reached = new BitSet();
        ArrayDeque<Integer> work = new ArrayDeque<>();
        reached.set(from);
        work.push(from);
        while (!work.isEmpty()) {
            int block = work.pop();
            for (int successor : controlFlow.blocks().get(block).successors()) {
                if (region.get(successor) && !reached.get(successor) && !controlFlow.isRetreating(block, successor)) {
                    reached.set(successor);
                    work.push(successor);
                }
            }
        }
        return reached;
    }

    public ControlFlowGraph controlFlow() {
        return controlFlow;
    }

    /** The block the region starts at: the loop's header, or the method's entry. */
    public int entry() {
        return entry;
    }

    /** The region's blocks. */
    public BitSet region() {
        return (BitSet) region.clone();
    }

    /** The rows, path by path: a fork's arms follow one another. */
    public List<Row> rows() {
        return rows;
    }

    public List<BlockSpan> blockSpans() {
        return spans;
    }

    /** Every arm of every fork; arms within an arm come before it. */
    public List<Arm> arms() {
        return arms;
    }

    public List<BackEdge> backEdges() {
        return backEdges;
    }

    public List<Elision> elisions() {
        return elisions;
    }

    /** Whether the walk stopped at {@link #MAXIMUM_ROWS}. */
    public boolean truncated() {
        return truncated;
    }

    /** The costs the schedule was made with. */
    public InstructionCosts costs() {
        return costs;
    }

    /** The paths through the region, saturating at {@code Long.MAX_VALUE}. */
    public long paths() {
        return controlFlow.blocks().isEmpty() ? 0 : paths[entry];
    }
}
