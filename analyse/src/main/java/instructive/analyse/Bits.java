package instructive.analyse;

import java.util.BitSet;
import java.util.Collection;

/** Sets of instruction indexes as {@link BitSet}s. */
final class Bits {

    private Bits() {}

    static BitSet of(Collection<Integer> indexes) {
        BitSet bits = new BitSet();
        for (int i : indexes) {
            bits.set(i);
        }
        return bits;
    }
}
