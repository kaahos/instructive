package instructive.analyse.ilx;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.IntUnaryOperator;

/**
 * A decode DAG (ILX §4) derived by enumerating every key: a total function from keys to
 * forms, as a reduced, hash-consed decision diagram over a fixed partition of the key into
 * fields (A64's: its register fields), from the key's top field down. A field is tested only
 * where its values lead to different forms, and identical subtrees are one node.
 *
 * <p>Building calls the function on every key, in order, on a few threads; it is meant for
 * functions given by a decoder (AArch64: a word to the form of its shape), where the
 * enumeration is the only way to be sure the tree agrees with the decoder everywhere.
 */
public final class DecodeTree {
    /** Child words with this bit are leaves: the form is in the low 16 bits (§4.3). */
    public static final int LEAF = 0x8000_0000;
    /**
     * What {@code formOf} returns for a key whose form doesn't matter (A64: a word that doesn't
     * decode, which costs aren't looked up for): the tree gives it whichever form keeps it
     * smallest.
     */
    public static final int DONT_CARE = -1;
    // Internal leaf for DONT_CARE; reserved bits set, so never confused with a real leaf.
    private static final int ANY = LEAF | 0x7FF0_0000;
    // Keys are enumerated in chunks of at most this many low bits, each chunk on one thread.
    private static final int CHUNK_BITS = 24;

    // Node i tests key bits [shifts[i], shifts[i] + widths[i]) and has 2^width child words:
    // LEAF | form, or a node index.
    private final List<int[]> children;
    private final int[] shifts;
    private final int[] widths;
    private final int root;

    private DecodeTree(List<int[]> children, int[] shifts, int[] widths, int root) {
        this.children = children;
        this.shifts = shifts;
        this.widths = widths;
        this.root = root;
    }

    /**
     * The tree of {@code formOf} over keys made of fields of {@code widths} bits from bit 0
     * (each 1 to 8, at most 32 in all), calling it once per key on {@code threads} threads.
     * Forms must be in 0..0xFFFF, optionally with a predicate (§4.4) in bits 16-19, which the
     * leaf keeps.
     */
    public static DecodeTree build(IntUnaryOperator formOf, int[] widths, int threads) {
        int keyBits = 0;
        for (int width : widths) {
            if (width < 1 || width > 8) {
                throw new IllegalArgumentException("field width " + width);
            }
            keyBits += width;
        }
        if (keyBits <= 0 || keyBits > 32) {
            throw new IllegalArgumentException("key bits " + keyBits);
        }
        // Chunks are the lowest fields that fit in CHUNK_BITS, each enumerated on one thread.
        int chunkFields = 0;
        int chunkBits = 0;
        while (chunkFields < widths.length && chunkBits + widths[chunkFields] <= CHUNK_BITS) {
            chunkBits += widths[chunkFields++];
        }
        int[] low = Arrays.copyOfRange(widths, 0, chunkFields);
        int[] high = Arrays.copyOfRange(widths, chunkFields, widths.length);
        int bits = chunkBits;
        int chunks = 1 << (keyBits - chunkBits);
        ExecutorService executor = Executors.newFixedThreadPool(threads, runnable -> {
            Thread thread = new Thread(runnable, "decode-tree");
            thread.setDaemon(true);
            return thread;
        });
        try {
            List<Future<Chunk>> futures = new ArrayList<>();
            for (int c = 0; c < chunks; c++) {
                long base = (long) c << chunkBits;
                futures.add(executor.submit(() -> chunk(formOf, base, bits, low)));
            }
            // The levels above the chunks, from chunk roots in key order.
            Interner global = new Interner();
            Levels top = new Levels(high, chunkBits, global);
            for (Future<Chunk> future : futures) {
                Chunk chunk = future.get();
                top.push(chunk.interner.copyInto(global, chunk.root));
            }
            int root = top.result();
            // Only if no key had a form.
            return global.tree(root == ANY ? LEAF : root);
        } catch (Exception e) {
            throw new IllegalStateException("building the decode tree failed", e);
        } finally {
            executor.shutdownNow();
        }
    }

    private record Chunk(Interner interner, int root) {}

    /** {@link #build(IntUnaryOperator, int[], int)} with fields of {@code width} bits over {@code keyBits} bits. */
    public static DecodeTree build(IntUnaryOperator formOf, int keyBits, int threads) {
        return build(formOf, uniform(keyBits, 4), threads);
    }

    /** {@code keyBits} bits as fields of {@code width} bits. */
    public static int[] uniform(int keyBits, int width) {
        if (keyBits <= 0 || keyBits > 32 || width < 1 || width > 8 || keyBits % width != 0) {
            throw new IllegalArgumentException(keyBits + " bits in fields of " + width);
        }
        int[] widths = new int[keyBits / width];
        Arrays.fill(widths, width);
        return widths;
    }

    private static Chunk chunk(IntUnaryOperator formOf, long base, int bits, int[] widths) {
        Interner interner = new Interner();
        Levels level = new Levels(widths, 0, interner);
        long end = base + (1L << bits);
        for (long key = base; key < end; key++) {
            int form = formOf.applyAsInt((int) key);
            int word;
            if (form == DONT_CARE) {
                word = ANY;
            } else if (form < 0 || form > 0xF_FFFF) {
                throw new IllegalArgumentException("form " + form + " for key " + Long.toHexString(key));
            } else {
                word = LEAF | form;
            }
            level.push(word);
        }
        return new Chunk(interner, level.result());
    }

    // Collects child words level by level, low fields first: every 2^width words at a level
    // become one word at the level above (the shared child, or an interned node).
    private static final class Levels {
        private final int[][] pending;
        private final int[] counts;
        private final int[] shifts;
        private final Interner interner;
        private static final int NONE = 0x7FFF_FFFF;
        private int single = NONE;

        Levels(int[] widths, int lowShift, Interner interner) {
            pending = new int[widths.length][];
            counts = new int[widths.length];
            shifts = new int[widths.length];
            int shift = lowShift;
            for (int i = 0; i < widths.length; i++) {
                pending[i] = new int[1 << widths[i]];
                shifts[i] = shift;
                shift += widths[i];
            }
            this.interner = interner;
        }

        void push(int word) {
            if (pending.length == 0) {
                // No fields to test here: the one word is the result.
                if (single != NONE) {
                    throw new IllegalStateException("more keys than levels");
                }
                single = word;
                return;
            }
            int level = 0;
            while (true) {
                if (level == pending.length) {
                    throw new IllegalStateException("more keys than levels");
                }
                pending[level][counts[level]++] = word;
                if (counts[level] < pending[level].length) {
                    return;
                }
                counts[level] = 0;
                word = interner.reduce(shifts[level], pending[level]);
                level++;
                if (level == pending.length) {
                    pending[level - 1][0] = word;
                    counts[level - 1] = -1;
                    return;
                }
            }
        }

        int result() {
            if (pending.length == 0) {
                if (single == NONE) {
                    throw new IllegalStateException("keys missing");
                }
                return single;
            }
            if (counts[pending.length - 1] != -1) {
                throw new IllegalStateException("keys missing");
            }
            return pending[pending.length - 1][0];
        }
    }

    // Hash-conses nodes: (shift, children) to an index; the width is the children's count.
    private static final class Interner {
        private final List<int[]> children = new ArrayList<>();
        private final List<Integer> shifts = new ArrayList<>();
        private final Map<Key, Integer> ids = new HashMap<>();

        private record Key(int shift, int[] children) {
            @Override
            public boolean equals(Object other) {
                return other instanceof Key key && key.shift == shift && Arrays.equals(key.children, children);
            }

            @Override
            public int hashCode() {
                return 31 * shift + Arrays.hashCode(children);
            }
        }

        // One child word for a field's children: the child itself when they agree, ignoring
        // don't-cares. Otherwise don't-cares become the commonest other child (the lowest of
        // ties), which is greedy: it decides here what they are, as the subtree is interned.
        int reduce(int shift, int[] words) {
            int common = ANY;
            int commonCount = 0;
            boolean same = true;
            for (int i = 0; i < words.length; i++) {
                int word = words[i];
                if (word == ANY) {
                    continue;
                }
                if (common == ANY) {
                    common = word;
                } else if (word != common) {
                    same = false;
                }
            }
            if (same) {
                return common;
            }
            for (int i = 0; i < words.length; i++) {
                if (words[i] == ANY) {
                    continue;
                }
                int count = 0;
                for (int word : words) {
                    count += word == words[i] ? 1 : 0;
                }
                if (count > commonCount || count == commonCount && Integer.compareUnsigned(words[i], common) < 0) {
                    common = words[i];
                    commonCount = count;
                }
            }
            int[] copy = words.clone();
            for (int i = 0; i < copy.length; i++) {
                if (copy[i] == ANY) {
                    copy[i] = common;
                }
            }
            return ids.computeIfAbsent(new Key(shift, copy), key -> {
                children.add(copy);
                shifts.add(shift);
                return children.size() - 1;
            });
        }

        // Re-interns a word of this interner's into `target`.
        int copyInto(Interner target, int word) {
            return copy(target, word, new HashMap<>());
        }

        private int copy(Interner target, int word, Map<Integer, Integer> done) {
            if ((word & LEAF) != 0) {
                return word;  // ANY included: only a chunk's root can be ANY
            }
            Integer copied = done.get(word);
            if (copied != null) {
                return copied;
            }
            int[] original = children.get(word);
            int[] translated = new int[original.length];
            for (int i = 0; i < original.length; i++) {
                translated[i] = copy(target, original[i], done);
            }
            int result = target.reduce(shifts.get(word), translated);
            done.put(word, result);
            return result;
        }

        DecodeTree tree(int root) {
            return new DecodeTree(children, shifts.stream().mapToInt(Integer::intValue).toArray(),
                    children.stream().mapToInt(c -> Integer.numberOfTrailingZeros(c.length)).toArray(), root);
        }
    }

    /** The form of {@code key}, by walking the tree. */
    public int lookup(int key) {
        int word = root;
        while ((word & LEAF) == 0) {
            word = children.get(word)[(key >>> shifts[word]) & ((1 << widths[word]) - 1)];
        }
        return word & 0xFFFF;
    }

    /** The number of nodes. */
    public int nodeCount() {
        return children.size();
    }

    /** The bytes its nodes take in a {@code TREE} section: a header and 2^width child words each. */
    public int byteSize() {
        int size = 0;
        for (int[] node : children) {
            size += 4 + 4 * node.length;
        }
        return size;
    }

    /** The longest path's number of nodes. */
    public int depth() {
        int[] depths = new int[children.size()];
        return depth(root, depths);
    }

    private int depth(int word, int[] depths) {
        if ((word & LEAF) != 0) {
            return 0;
        }
        if (depths[word] == 0) {
            int deepest = 0;
            for (int child : children.get(word)) {
                deepest = Math.max(deepest, depth(child, depths));
            }
            depths[word] = deepest + 1;
        }
        return depths[word];
    }

    /** The root's child word: a node index, or {@link #LEAF} | form if every key has one form. */
    int root() {
        return root;
    }

    int shift(int node) {
        return shifts[node];
    }

    int width(int node) {
        return widths[node];
    }

    int[] children(int node) {
        return children.get(node);
    }

    /**
     * The nodes in the order §8.3 asks: depth-first pre-order from the root, children in
     * index order, each node once.
     */
    List<Integer> preorder() {
        List<Integer> order = new ArrayList<>();
        if ((root & LEAF) == 0) {
            boolean[] seen = new boolean[children.size()];
            visit(root, seen, order);
        }
        return order;
    }

    private void visit(int node, boolean[] seen, List<Integer> order) {
        // Recursion as deep as the tree: at most 8 levels for 32-bit keys.
        seen[node] = true;
        order.add(node);
        for (int child : children.get(node)) {
            if ((child & LEAF) == 0 && !seen[child]) {
                visit(child, seen, order);
            }
        }
    }
}
