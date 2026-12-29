package instructive.analyse;

import instructive.analyse.CardMarkModel.Add;
import instructive.analyse.CardMarkModel.CardCheck;
import instructive.analyse.CardMarkModel.CardIndex;
import instructive.analyse.CardMarkModel.Compare;
import instructive.analyse.CardMarkModel.Fence;
import instructive.analyse.CardMarkModel.Move;
import instructive.analyse.CardMarkModel.Operation;
import instructive.disassemble.InstructionKind;
import instructive.disassemble.RegisterUsage;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The roots of values within one loop's body, traced back through adds and moves, for
 * {@link CardMarkRule} and {@link G1PostBarrierRule}. A root is an instruction in the body
 * that may compute the value (an add on the way is one too), or an invariant register the
 * body doesn't write, standing for its value. Roots are ints: an instruction's index, or
 * for an invariant register {@code -1 - id}, by an id given each register in the order
 * met ({@link #isInstruction}). The walk goes at most {@link #MAXIMUM_DEPTH} steps back and
 * never through an instruction twice. Not thread-safe.
 */
final class CardRoots {

    /** How many adds and moves a value is traced back through. */
    static final int MAXIMUM_DEPTH = 8;

    /** Whether a root is an instruction (not an invariant register). */
    static boolean isInstruction(int root) {
        return root >= 0;
    }

    // Invariant registers' ids, in the order met.
    private final Map<String, Integer> invariantIds = new HashMap<>();

    private int invariant(String register) {
        Integer id = invariantIds.get(register);
        if (id == null) {
            id = invariantIds.size();
            invariantIds.put(register, id);
        }
        return -1 - id;
    }

    /**
     * Distinct roots, in the order found: a handful, searched in order. Those {@link #of}
     * gives are cached, so not to be changed.
     */
    static final class Roots {
        private int[] roots;
        private int size;

        Roots(int capacity) {
            roots = new int[Math.max(1, capacity)];
        }

        int size() {
            return size;
        }

        int root(int k) {
            return roots[k];
        }

        boolean contains(int root) {
            for (int k = 0; k < size; k++) {
                if (roots[k] == root) {
                    return true;
                }
            }
            return false;
        }

        void add(int root) {
            if (contains(root)) {
                return;
            }
            if (size == roots.length) {
                roots = Arrays.copyOf(roots, size * 2);
            }
            roots[size++] = root;
        }
    }

    private static final Roots NO_ROOTS = new Roots(1);

    /** Roots, each with the instructions on the path to it: {@link #withPaths}'. */
    static final class RootPaths {
        private final Roots roots = new Roots(4);
        private BitSet[] paths = new BitSet[4];

        int size() {
            return roots.size();
        }

        int root(int k) {
            return roots.root(k);
        }

        /** The path to the {@code k}th root. */
        BitSet path(int k) {
            return paths[k];
        }

        // Records a root with a copy of its path, unless already there.
        void addIfAbsent(int root, BitSet path) {
            if (roots.contains(root)) {
                return;
            }
            int k = roots.size();
            roots.add(root);
            if (k == paths.length) {
                paths = Arrays.copyOf(paths, k * 2);
            }
            paths[k] = (BitSet) path.clone();
        }
    }

    private final DependencyGraph graph;
    private final Operation[] described;
    private final BitSet body;
    // The roots of (user, register), by user then register.
    private final RegisterCache<Roots> cache;
    // Built on first use: each root of a reference store's address, with the stores whose
    // address it is a root of; each root of a card index's source, with those card indexes.
    // A barrier then looks its store up by its own roots instead of asking every store.
    private InstructionsByRoot storesByAddressRoot;
    private InstructionsByRoot cardIndexesBySourceRoot;
    // Also on first use: each root of a card check's address, with those checks; each root of
    // a compare with a non-zero value, with those compares; the fences. A barrier's checks
    // are then looked up, not searched for across the body.
    private InstructionsByRoot cardChecksByAddressRoot;
    private InstructionsByRoot nonZeroComparesByRoot;
    private BitSet fences;

    CardRoots(DependencyGraph graph, Operation[] described, BitSet body) {
        this.graph = graph;
        this.described = described;
        this.body = body;
        this.cache = new RegisterCache<>(Math.max(0, body.nextSetBit(0)));
    }

    BitSet body() {
        return body;
    }

    /** The roots of `registers` at `user`, without the instructions on the way. */
    Roots of(int user, List<String> registers) {
        if (registers.size() == 1) {
            return of(user, registers.get(0));
        }
        Roots roots = new Roots(4);
        for (String register : registers) {
            Roots of = of(user, register);
            for (int k = 0; k < of.size(); k++) {
                roots.add(of.root(k));
            }
        }
        return roots;
    }

    /** Whether `registers` at `user` have a root in `other`: {@link #of}'s, without building the union. */
    boolean intersects(int user, List<String> registers, Roots other) {
        for (String register : registers) {
            Roots roots = of(user, register);
            for (int k = 0; k < roots.size(); k++) {
                if (other.contains(roots.root(k))) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Whether `root` is a root of `registers` at `user`: {@link #of}'s, without building the union. */
    boolean contains(int user, List<String> registers, int root) {
        for (String register : registers) {
            if (of(user, register).contains(root)) {
                return true;
            }
        }
        return false;
    }

    /**
     * The roots of `register` at `user`, without the instructions on the way: the same as
     * {@link #withPaths}' keys. Breadth first, so each (instruction, register) is reached
     * first by a shortest walk; a shortest walk never repeats an instruction (going on from
     * its first visit would be shorter), so the depth-first walk's simple paths reach no
     * more within the depth.
     */
    Roots of(int user, String register) {
        return cache.get(user, register, r -> trace(user, r));
    }

    // The breadth-first queue, reused: every (instruction, register) reached is queued once,
    // so it is also the set of those seen (a handful: depth is bounded).
    private int[] queuedUsers = new int[16];
    private String[] queuedRegisters = new String[16];
    private int[] queuedDepths = new int[16];
    private int queued;

    // Breadth first from `register` at `user`, as {@link #of} describes.
    private Roots trace(int user, String register) {
        Roots roots = new Roots(4);
        queued = 0;
        enqueue(user, register, 0);
        for (int next = 0; next < queued; next++) {
            int stepUser = queuedUsers[next];
            String stepRegister = queuedRegisters[next];
            int depth = queuedDepths[next];
            int[] writers = writers(stepUser, stepRegister);
            if (writers.length == 0) {
                roots.add(invariant(stepRegister));
            }
            for (int writer : writers) {
                Operation operation = operation(writer);
                if (operation instanceof Move move) {
                    follow(writer, move.source(), depth + 1);
                } else if (operation instanceof Add add) {
                    roots.add(writer);
                    for (String source : add.sources()) {
                        follow(writer, source, depth + 1);
                    }
                } else {
                    roots.add(writer);
                }
            }
        }
        return roots.size() == 0 ? NO_ROOTS : roots;
    }

    private void follow(int user, String register, int depth) {
        if (depth > MAXIMUM_DEPTH) {
            return;
        }
        for (int k = 0; k < queued; k++) {
            if (queuedUsers[k] == user && queuedRegisters[k].equals(register)) {
                return;
            }
        }
        enqueue(user, register, depth);
    }

    private void enqueue(int user, String register, int depth) {
        if (queued == queuedUsers.length) {
            int length = queued * 2;
            queuedUsers = Arrays.copyOf(queuedUsers, length);
            queuedRegisters = Arrays.copyOf(queuedRegisters, length);
            queuedDepths = Arrays.copyOf(queuedDepths, length);
        }
        queuedUsers[queued] = user;
        queuedRegisters[queued] = register;
        queuedDepths[queued] = depth;
        queued++;
    }

    /**
     * The roots of `registers` at `user`, each with the adds and moves on the first path to
     * it found depth first, in the order found.
     */
    RootPaths withPaths(int user, List<String> registers) {
        RootPaths roots = new RootPaths();
        for (String register : registers) {
            withPaths(user, register, new BitSet(), roots, 0);
        }
        return roots;
    }

    private void withPaths(int user, String register, BitSet path, RootPaths roots, int depth) {
        if (depth > MAXIMUM_DEPTH) {
            return;
        }
        int[] writers = writers(user, register);
        if (writers.length == 0) {
            // Not written in the loop: the register itself, such as an object the loop
            // stores into, is the value's source.
            roots.addIfAbsent(invariant(register), path);
        }
        // One path, extended and restored: copied only when a root is recorded.
        for (int writer : writers) {
            Operation operation = operation(writer);
            if (path.get(writer)) {
                continue;
            }
            if (operation instanceof Move move) {
                path.set(writer);
                withPaths(writer, move.source(), path, roots, depth + 1);
                path.clear(writer);
            } else if (operation instanceof Add add) {
                roots.addIfAbsent(writer, path);
                path.set(writer);
                for (String source : add.sources()) {
                    withPaths(writer, source, path, roots, depth + 1);
                }
                path.clear(writer);
            } else {
                roots.addIfAbsent(writer, path);
            }
        }
    }

    /**
     * The stores in the body that store registers to an address of registers, whose address
     * registers have a root in `roots`: the stores `s` for which {@link #intersects}(s,
     * address registers, roots) holds.
     */
    BitSet storesAddressedFrom(Roots roots) {
        if (storesByAddressRoot == null) {
            storesByAddressRoot = new InstructionsByRoot();
            for (int i = body.nextSetBit(0); i >= 0; i = body.nextSetBit(i + 1)) {
                if (graph.instruction(i).kind() != InstructionKind.STORE) {
                    continue;
                }
                RegisterUsage usage = graph.usage(i);
                List<String> address = addressRegisters(usage);
                if (!usage.stored().isEmpty() && !address.isEmpty()) {
                    index(storesByAddressRoot, i, address);
                }
            }
        }
        return meeting(storesByAddressRoot, roots);
    }

    /**
     * The card indexes in the body whose source has a root in `roots`: those `c` for which
     * {@link #intersects}(c, its source, roots) holds.
     */
    BitSet cardIndexesFrom(Roots roots) {
        if (cardIndexesBySourceRoot == null) {
            cardIndexesBySourceRoot = new InstructionsByRoot();
            for (int i = body.nextSetBit(0); i >= 0; i = body.nextSetBit(i + 1)) {
                if (operation(i) instanceof CardIndex index) {
                    index(cardIndexesBySourceRoot, i, List.of(index.source()));
                }
            }
        }
        return meeting(cardIndexesBySourceRoot, roots);
    }

    /**
     * The card checks in the body whose address has `root` among its roots, ascending: those
     * `c` for which {@link #contains}(c, its address, root) holds. Read with
     * {@link InstructionsByRoot#start} and so on, by `root`.
     */
    InstructionsByRoot cardChecksAddressedFrom(int root) {
        if (cardChecksByAddressRoot == null) {
            cardChecksByAddressRoot = new InstructionsByRoot();
            for (int i = body.nextSetBit(0); i >= 0; i = body.nextSetBit(i + 1)) {
                if (operation(i) instanceof CardCheck check) {
                    index(cardChecksByAddressRoot, i, check.address());
                }
            }
        }
        return cardChecksByAddressRoot;
    }

    /**
     * Whether a compare in the body with a non-zero value compares a value with `root` among
     * its roots: some {@link Compare} `c`, value not 0, whose register's roots at `c` contain it.
     */
    boolean comparedWithNonZero(int root) {
        if (nonZeroComparesByRoot == null) {
            nonZeroComparesByRoot = new InstructionsByRoot();
            for (int i = body.nextSetBit(0); i >= 0; i = body.nextSetBit(i + 1)) {
                if (operation(i) instanceof Compare compare && compare.value() != 0) {
                    index(nonZeroComparesByRoot, i, List.of(compare.register()));
                }
            }
        }
        return nonZeroComparesByRoot.has(root);
    }

    /** The fences in the body, ascending. Not to be changed. */
    BitSet fences() {
        if (fences == null) {
            fences = new BitSet();
            for (int i = body.nextSetBit(0); i >= 0; i = body.nextSetBit(i + 1)) {
                if (operation(i) instanceof Fence) {
                    fences.set(i);
                }
            }
        }
        return fences;
    }

    /** A store's address registers: what it reads but doesn't store. */
    static List<String> addressRegisters(RegisterUsage usage) {
        List<String> address = new ArrayList<>(usage.reads());
        address.removeAll(usage.stored());
        return address;
    }

    private void index(InstructionsByRoot into, int instruction, List<String> registers) {
        for (String register : registers) {
            Roots roots = of(instruction, register);
            for (int k = 0; k < roots.size(); k++) {
                into.add(roots.root(k), instruction);
            }
        }
    }

    private static BitSet meeting(InstructionsByRoot byRoot, Roots roots) {
        BitSet found = new BitSet();
        for (int k = 0; k < roots.size(); k++) {
            byRoot.addTo(roots.root(k), found);
        }
        return found;
    }

    // The instructions in the body writing `register` that reach `user`, ascending.
    private int[] writers(int user, String register) {
        return graph.writersIn(user, register, body);
    }

    private Operation operation(int i) {
        return described[i];
    }
}
