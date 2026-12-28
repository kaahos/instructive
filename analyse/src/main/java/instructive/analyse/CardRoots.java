package instructive.analyse;

import instructive.analyse.CardMarkModel.Add;
import instructive.analyse.CardMarkModel.CardIndex;
import instructive.analyse.CardMarkModel.Move;
import instructive.analyse.CardMarkModel.Operation;
import instructive.disassemble.InstructionKind;
import instructive.disassemble.RegisterUsage;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The roots of values within one loop's body, traced back through adds and moves, for
 * {@link CardMarkRule} and {@link G1PostBarrierRule}. A root is an instruction in the body
 * that may compute the value (an add on the way is one too), or an {@link Invariant}
 * register the body doesn't write. The walk goes at most {@link #MAXIMUM_DEPTH} steps back
 * and never through an instruction twice. Not thread-safe.
 */
final class CardRoots {

    /** How many adds and moves a value is traced back through. */
    static final int MAXIMUM_DEPTH = 8;

    /** A register the loop doesn't write, standing for its value as a root. */
    record Invariant(String register) {}

    private final DependencyGraph graph;
    private final List<Optional<Operation>> described;
    private final BitSet body;
    // The roots of (user, register), by user then register.
    private final Map<Integer, Map<String, Set<Object>>> cache = new HashMap<>();
    // Built on first use: each root of a reference store's address, with the stores whose
    // address it is a root of; each root of a card index's source, with those card indexes.
    // A barrier then looks its store up by its own roots instead of asking every store.
    private Map<Object, BitSet> storesByAddressRoot;
    private Map<Object, BitSet> cardIndexesBySourceRoot;

    CardRoots(DependencyGraph graph, List<Optional<Operation>> described, BitSet body) {
        this.graph = graph;
        this.described = described;
        this.body = body;
    }

    BitSet body() {
        return body;
    }

    /** The roots of `registers` at `user`, without the instructions on the way. */
    Set<Object> of(int user, List<String> registers) {
        if (registers.size() == 1) {
            return of(user, registers.get(0));
        }
        Set<Object> roots = new HashSet<>();
        for (String register : registers) {
            roots.addAll(of(user, register));
        }
        return roots;
    }

    /** Whether `registers` at `user` have a root in `other`: {@link #of}'s, without building the union. */
    boolean intersects(int user, List<String> registers, Set<Object> other) {
        for (String register : registers) {
            Set<Object> roots = of(user, register);
            Set<Object> small = roots.size() <= other.size() ? roots : other;
            Set<Object> large = small == roots ? other : roots;
            for (Object root : small) {
                if (large.contains(root)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Whether `root` is a root of `registers` at `user`: {@link #of}'s, without building the union. */
    boolean contains(int user, List<String> registers, Object root) {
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
    Set<Object> of(int user, String register) {
        return cache.computeIfAbsent(user, u -> new HashMap<>()).computeIfAbsent(register, r -> trace(user, r));
    }

    // Breadth first from `register` at `user`, as {@link #of} describes.
    private Set<Object> trace(int user, String register) {
        Set<Object> roots = new HashSet<>();
        Map<Integer, Set<String>> seen = new HashMap<>();
        ArrayDeque<Step> work = new ArrayDeque<>();
        work.add(new Step(user, register, 0));
        seen.computeIfAbsent(user, u -> new HashSet<>()).add(register);
        while (!work.isEmpty()) {
            Step step = work.poll();
            BitSet writers = writers(step.user, step.register);
            if (writers.isEmpty()) {
                roots.add(new Invariant(step.register));
            }
            for (int writer = writers.nextSetBit(0); writer >= 0; writer = writers.nextSetBit(writer + 1)) {
                Operation operation = operation(writer);
                if (operation instanceof Move move) {
                    follow(writer, move.source(), step.depth + 1, seen, work);
                } else if (operation instanceof Add add) {
                    roots.add(writer);
                    for (String source : add.sources()) {
                        follow(writer, source, step.depth + 1, seen, work);
                    }
                } else {
                    roots.add(writer);
                }
            }
        }
        return Set.copyOf(roots);
    }

    private record Step(int user, String register, int depth) {}

    private static void follow(int user, String register, int depth, Map<Integer, Set<String>> seen,
            ArrayDeque<Step> work) {
        if (depth <= MAXIMUM_DEPTH && seen.computeIfAbsent(user, u -> new HashSet<>()).add(register)) {
            work.add(new Step(user, register, depth));
        }
    }

    /**
     * The roots of `registers` at `user`, each with the adds and moves on the first path to
     * it found depth first, in the order found.
     */
    Map<Object, BitSet> withPaths(int user, List<String> registers) {
        Map<Object, BitSet> roots = new LinkedHashMap<>();
        for (String register : registers) {
            withPaths(user, register, new BitSet(), roots, 0);
        }
        return roots;
    }

    private void withPaths(int user, String register, BitSet path, Map<Object, BitSet> roots, int depth) {
        if (depth > MAXIMUM_DEPTH) {
            return;
        }
        BitSet writers = writers(user, register);
        if (writers.isEmpty()) {
            // Not written in the loop: the register itself, such as an object the loop
            // stores into, is the value's source.
            roots.computeIfAbsent(new Invariant(register), root -> (BitSet) path.clone());
        }
        // One path, extended and restored: copied only when a root is recorded.
        for (int writer = writers.nextSetBit(0); writer >= 0; writer = writers.nextSetBit(writer + 1)) {
            Operation operation = operation(writer);
            if (path.get(writer)) {
                continue;
            }
            if (operation instanceof Move move) {
                path.set(writer);
                withPaths(writer, move.source(), path, roots, depth + 1);
                path.clear(writer);
            } else if (operation instanceof Add add) {
                roots.computeIfAbsent(writer, root -> (BitSet) path.clone());
                path.set(writer);
                for (String source : add.sources()) {
                    withPaths(writer, source, path, roots, depth + 1);
                }
                path.clear(writer);
            } else {
                roots.computeIfAbsent(writer, root -> (BitSet) path.clone());
            }
        }
    }

    /**
     * The stores in the body that store registers to an address of registers, whose address
     * registers have a root in `roots`: the stores `s` for which {@link #intersects}(s,
     * address registers, roots) holds.
     */
    BitSet storesAddressedFrom(Set<Object> roots) {
        if (storesByAddressRoot == null) {
            storesByAddressRoot = new HashMap<>();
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
    BitSet cardIndexesFrom(Set<Object> roots) {
        if (cardIndexesBySourceRoot == null) {
            cardIndexesBySourceRoot = new HashMap<>();
            for (int i = body.nextSetBit(0); i >= 0; i = body.nextSetBit(i + 1)) {
                if (operation(i) instanceof CardIndex index) {
                    index(cardIndexesBySourceRoot, i, List.of(index.source()));
                }
            }
        }
        return meeting(cardIndexesBySourceRoot, roots);
    }

    /** A store's address registers: what it reads but doesn't store. */
    static List<String> addressRegisters(RegisterUsage usage) {
        List<String> address = new ArrayList<>(usage.reads());
        address.removeAll(usage.stored());
        return address;
    }

    private void index(Map<Object, BitSet> into, int instruction, List<String> registers) {
        for (String register : registers) {
            for (Object root : of(instruction, register)) {
                into.computeIfAbsent(root, r -> new BitSet()).set(instruction);
            }
        }
    }

    private static BitSet meeting(Map<Object, BitSet> byRoot, Set<Object> roots) {
        BitSet found = new BitSet();
        for (Object root : roots) {
            BitSet with = byRoot.get(root);
            if (with != null) {
                found.or(with);
            }
        }
        return found;
    }

    // The instructions in the body writing `register` that reach `user`.
    private BitSet writers(int user, String register) {
        BitSet writers = new BitSet();
        for (int[] candidates : new int[][] {graph.writersOf(user), graph.carriedWritersOf(user)}) {
            for (int writer : candidates) {
                if (body.get(writer) && graph.usage(writer).writes().contains(register)) {
                    writers.set(writer);
                }
            }
        }
        return writers;
    }

    private Operation operation(int i) {
        return described.get(i).orElse(null);
    }
}
