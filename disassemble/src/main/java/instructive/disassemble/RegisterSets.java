package instructive.disassemble;

import java.util.AbstractSet;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.NoSuchElementException;
import java.util.Set;

/**
 * Small sets of register names in the order they were added, as register models build them
 * for every instruction: a handful of names each, so a list with a linear check costs less
 * than a hash set and its entries. Order matters to callers (it decides the order of
 * dependencies), which rules out {@link Set#of}, whose iteration order varies from run to run.
 */
public final class RegisterSets {

    private RegisterSets() {}

    /** A reusable set to build one in: cleared and filled, then {@linkplain #freeze() frozen}. */
    public static final class Builder extends AbstractSet<String> {
        private final ArrayList<String> names = new ArrayList<>();

        @Override
        public boolean add(String name) {
            if (names.contains(name)) {
                return false;
            }
            names.add(name);
            return true;
        }

        @Override
        public boolean contains(Object o) {
            return names.contains(o);
        }

        @Override
        public Iterator<String> iterator() {
            return names.iterator();
        }

        @Override
        public int size() {
            return names.size();
        }

        @Override
        public void clear() {
            names.clear();
        }

        /** An immutable copy, in the same order. */
        public Set<String> freeze() {
            return names.isEmpty() ? Set.of() : new Frozen(names.toArray(new String[0]));
        }
    }

    /** An immutable copy of {@code names} in its iteration order, which must be distinct. */
    public static Set<String> copyOf(Collection<String> names) {
        return names.isEmpty() ? Set.of() : new Frozen(names.toArray(new String[0]));
    }

    private static final class Frozen extends AbstractSet<String> {
        private final String[] names;

        Frozen(String[] names) {
            this.names = names;
        }

        @Override
        public boolean contains(Object o) {
            for (String name : names) {
                if (name.equals(o)) {
                    return true;
                }
            }
            return false;
        }

        @Override
        public Iterator<String> iterator() {
            return new Iterator<>() {
                private int next;

                @Override
                public boolean hasNext() {
                    return next < names.length;
                }

                @Override
                public String next() {
                    if (next == names.length) {
                        throw new NoSuchElementException();
                    }
                    return names[next++];
                }
            };
        }

        @Override
        public int size() {
            return names.length;
        }
    }
}
