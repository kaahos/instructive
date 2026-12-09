package instructive.analyse.ilx;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.function.IntUnaryOperator;
import org.junit.jupiter.api.Test;

/** Decode trees derived by enumeration, on 16- and 20-bit keys. */
class DecodeTreeTest {

    // Like an encoding space: the top nibble picks a class; one class splits on a register
    // field's value, another on whether two fields are equal.
    private static final IntUnaryOperator FORMS = key -> {
        int top = (key >>> 12) & 0xF;
        if (top == 0x8) {
            return (key & 0x1F) == 31 ? 3 : 2;
        }
        if (top == 0x9) {
            return ((key >>> 5) & 0x7) == (key & 0x7) ? 5 : 4;
        }
        return top < 4 ? 1 : 0;
    };

    @Test
    void agreesWithTheFunctionOnEveryKey() {
        DecodeTree tree = DecodeTree.build(FORMS, 16, 2);
        for (int key = 0; key < 1 << 16; key++) {
            assertEquals(FORMS.applyAsInt(key), tree.lookup(key), Integer.toHexString(key));
        }
        // Keys above the tested bits are ignored.
        assertEquals(FORMS.applyAsInt(0x801F), tree.lookup(0xABCD_801F));
        assertTrue(tree.depth() <= 4, "depth " + tree.depth());
    }

    @Test
    void sharesIdenticalSubtrees() {
        // The same function of the low 16 bits over 20-bit keys: the top field leads to the
        // same subtree everywhere, so it isn't tested and the tree is the 16-bit one.
        DecodeTree small = DecodeTree.build(FORMS, 16, 1);
        DecodeTree wide = DecodeTree.build(key -> FORMS.applyAsInt(key & 0xFFFF), 20, 3);
        assertEquals(small.nodeCount(), wide.nodeCount());
        // One form everywhere: no node at all.
        DecodeTree constant = DecodeTree.build(key -> 7, 8, 1);
        assertEquals(0, constant.nodeCount());
        assertEquals(7, constant.lookup(0x12));
    }

    @Test
    void fillsDontCaresWithWhateverSharesBest() {
        // Form 2 where the low nibble is 3, don't-care where it is above 8, else 1: the
        // don't-cares take 1, so the tree tests the low nibble only where forms differ.
        DecodeTree tree = DecodeTree.build(key -> (key & 0xF) == 3 ? 2 : (key & 0xF) > 8 ? DecodeTree.DONT_CARE : 1, 8, 1);
        for (int key = 0; key < 256; key++) {
            int nibble = key & 0xF;
            assertEquals(nibble == 3 ? 2 : 1, tree.lookup(key), Integer.toHexString(key));
        }
        assertEquals(1, tree.nodeCount());
        // A field that only separates a form from don't-cares isn't tested.
        assertEquals(0, DecodeTree.build(key -> key < 128 ? 5 : DecodeTree.DONT_CARE, 8, 1).nodeCount());
    }

    @Test
    void takesFieldsOfAnyWidth() {
        int[] widths = {5, 5, 6};
        IntUnaryOperator forms = key -> (key & 0x1F) == (key >>> 5 & 0x1F) ? 2 : (key >>> 10) == 63 ? 3 : 1;
        DecodeTree tree = DecodeTree.build(forms, widths, 2);
        for (int key = 0; key < 1 << 16; key++) {
            assertEquals(forms.applyAsInt(key), tree.lookup(key), Integer.toHexString(key));
        }
    }

    @Test
    void buildsByteWideNodes() {
        DecodeTree tree = DecodeTree.build(FORMS, DecodeTree.uniform(16, 8), 1);
        for (int key = 0; key < 1 << 16; key++) {
            assertEquals(FORMS.applyAsInt(key), tree.lookup(key), Integer.toHexString(key));
        }
        // 8-bit nodes: at most two levels.
        assertTrue(tree.depth() <= 2);
    }

    @Test
    void refusesFormsOutOfRange() {
        assertThrows(IllegalStateException.class, () -> DecodeTree.build(key -> 0x10_0000, 8, 1));  // past form and predicate
        assertThrows(IllegalArgumentException.class, () -> DecodeTree.build(key -> 0, 6, 1));
    }
}
