package instructive.analyse;

import instructive.disassemble.Address;
import instructive.disassemble.Instruction;
import instructive.disassemble.MemoryAccess;
import instructive.disassemble.RegisterModel;
import instructive.disassemble.RegisterUsage;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * A register model that remembers what it said about each instruction text, across methods:
 * the architectures' models read only an instruction's mnemonic and operands (and whether
 * it was decoded), and most texts recur ({@code ldr w10, [x1, #0xc]}): of a {@code javac}
 * recording's 680K instructions without branch targets, 53K texts were distinct. Branches
 * with targets aren't remembered: their texts hold absolute addresses, so seldom recur.
 * Holds at most {@link #CAPACITY} texts, then passes the rest through. Not thread-safe:
 * meant to belong to one {@code Analysis}, used by one thread.
 */
public final class TextCachingRegisterModel implements RegisterModel {

    /** The most texts remembered. */
    static final int CAPACITY = 1 << 17;

    // Open addressing on (mnemonic, operands), at most half full; values per text.
    private static final int SLOTS = CAPACITY * 2;
    private static final Object UNSET = new Object();

    private final RegisterModel model;
    private final String[] mnemonics = new String[SLOTS];
    private final String[] operands = new String[SLOTS];
    private final Entry[] entries = new Entry[SLOTS];
    private int size;

    private static final class Entry {
        Object usage = UNSET;
        Object addresses = UNSET;
        Object memoryAccesses = UNSET;
        Object computedAddress = UNSET;
    }

    private TextCachingRegisterModel(RegisterModel model) {
        this.model = model;
    }

    /** {@code model} remembering what it says per text, or null for null. */
    public static RegisterModel of(RegisterModel model) {
        if (model == null || model instanceof TextCachingRegisterModel || model instanceof CachingRegisterModel) {
            return model;
        }
        return new TextCachingRegisterModel(model);
    }

    // The entry for the instruction's text, or null if it isn't remembered.
    private Entry entry(Instruction instruction) {
        if (!instruction.isDecoded() || instruction.branchTarget().isPresent()) {
            return null;
        }
        String mnemonic = instruction.mnemonic();
        String text = instruction.operands();
        int slot = (mnemonic.hashCode() * 31 + text.hashCode()) * 0x9E3779B9;
        slot = (slot ^ (slot >>> 16)) & (SLOTS - 1);
        while (mnemonics[slot] != null) {
            if (mnemonics[slot].equals(mnemonic) && operands[slot].equals(text)) {
                return entries[slot];
            }
            slot = (slot + 1) & (SLOTS - 1);
        }
        if (size == CAPACITY) {
            return null;
        }
        size++;
        mnemonics[slot] = mnemonic;
        operands[slot] = text;
        return entries[slot] = new Entry();
    }

    @Override
    public RegisterUsage usage(Instruction instruction) {
        Entry entry = entry(instruction);
        if (entry == null) {
            return model.usage(instruction);
        }
        if (entry.usage == UNSET) {
            entry.usage = model.usage(instruction);
        }
        return (RegisterUsage) entry.usage;
    }

    @Override
    @SuppressWarnings("unchecked")
    public Set<String> addresses(Instruction instruction) {
        Entry entry = entry(instruction);
        if (entry == null) {
            return model.addresses(instruction);
        }
        if (entry.addresses == UNSET) {
            entry.addresses = model.addresses(instruction);
        }
        return (Set<String>) entry.addresses;
    }

    @Override
    @SuppressWarnings("unchecked")
    public List<MemoryAccess> memoryAccesses(Instruction instruction) {
        Entry entry = entry(instruction);
        if (entry == null) {
            return model.memoryAccesses(instruction);
        }
        if (entry.memoryAccesses == UNSET) {
            // Shared across methods, so immutable (x86's model gives a list it built).
            entry.memoryAccesses = List.copyOf(model.memoryAccesses(instruction));
        }
        return (List<MemoryAccess>) entry.memoryAccesses;
    }

    @Override
    @SuppressWarnings("unchecked")
    public Optional<Map.Entry<String, Address>> computedAddress(Instruction instruction) {
        Entry entry = entry(instruction);
        if (entry == null) {
            return model.computedAddress(instruction);
        }
        if (entry.computedAddress == UNSET) {
            entry.computedAddress = model.computedAddress(instruction);
        }
        return (Optional<Map.Entry<String, Address>>) entry.computedAddress;
    }

    @Override
    public Optional<String> stackPointer() {
        return model.stackPointer();
    }
}
