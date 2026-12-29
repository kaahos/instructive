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
 * A register model that remembers what it said about each instruction encoding, across
 * methods. The architectures' models read an instruction's text (and whether it was
 * decoded), which follows from its encoding but for absolute addresses (a branch's target,
 * {@code adr}, a literal load's), and no answer depends on those: an instruction's registers
 * and memory operands are its encoding's. Most encodings recur ({@code ldr w10, [x1, #0xc]}):
 * of a {@code javac} recording's 680K instructions without branch targets, 45K words were
 * distinct. Keyed by length and bytes, so a lookup compares two longs and an int, not
 * strings. Branches with targets aren't remembered: the target's offset is in the encoding,
 * so they seldom recur (with them the table held 119K encodings, not 45K), and each method's
 * {@link CachingRegisterModel} asks about each instruction once anyway. Holds at most
 * {@link #CAPACITY} encodings, then passes the rest through. Not
 * thread-safe: meant to belong to one {@code Analysis}, used by one thread.
 */
public final class EncodingCachingRegisterModel implements RegisterModel {

    /** The most encodings remembered. */
    static final int CAPACITY = 1 << 16;

    // Open addressing on (length, bytes), at most half full: each entry holds its key, so
    // a probe reads the slot and the entry, which a hit needs anyway.
    private static final int SLOTS = CAPACITY * 2;
    private static final Object UNSET = new Object();

    private final RegisterModel model;
    private final Entry[] entries = new Entry[SLOTS];
    private int size;

    /** What the model said about one encoding, filled in as asked. */
    static final class Entry {
        private final int length;
        private final long low;
        private final long high;
        private Object usage = UNSET;
        private Object addresses = UNSET;
        private Object memoryAccesses = UNSET;
        private Object computedAddress = UNSET;
        private RegisterNumbers.Numbered numbered;
        // IssueSchedule.laneClass, or -1 until asked.
        private int laneClass = -1;

        int laneClass(Instruction instruction) {
            if (laneClass < 0) {
                laneClass = IssueSchedule.laneClass(instruction);
            }
            return laneClass;
        }

        Entry(int length, long low, long high) {
            this.length = length;
            this.low = low;
            this.high = high;
        }

        RegisterNumbers.Numbered numbered(EncodingCachingRegisterModel shared, Instruction instruction) {
            if (numbered == null) {
                numbered = shared.numbers.numbered(usage(shared.model, instruction), shared.stackPointer);
            }
            return numbered;
        }

        RegisterUsage usage(RegisterModel model, Instruction instruction) {
            if (usage == UNSET) {
                usage = model.usage(instruction);
            }
            return (RegisterUsage) usage;
        }

        @SuppressWarnings("unchecked")
        Set<String> addresses(RegisterModel model, Instruction instruction) {
            if (addresses == UNSET) {
                addresses = model.addresses(instruction);
            }
            return (Set<String>) addresses;
        }

        @SuppressWarnings("unchecked")
        List<MemoryAccess> memoryAccesses(RegisterModel model, Instruction instruction) {
            if (memoryAccesses == UNSET) {
                // Shared across methods, so immutable (x86's model gives a list it built).
                memoryAccesses = List.copyOf(model.memoryAccesses(instruction));
            }
            return (List<MemoryAccess>) memoryAccesses;
        }

        @SuppressWarnings("unchecked")
        Optional<Map.Entry<String, Address>> computedAddress(RegisterModel model, Instruction instruction) {
            if (computedAddress == UNSET) {
                computedAddress = model.computedAddress(instruction);
            }
            return (Optional<Map.Entry<String, Address>>) computedAddress;
        }
    }

    /** The model this remembers answers of. */
    RegisterModel model() {
        return model;
    }

    // Register numbers for every method this serves, and the stack pointer's name.
    private final RegisterNumbers numbers = new RegisterNumbers();
    private final String stackPointer;

    private EncodingCachingRegisterModel(RegisterModel model) {
        this.model = model;
        this.stackPointer = model.stackPointer().orElse(null);
    }

    /** The register numbers of every method this serves. */
    RegisterNumbers numbers() {
        return numbers;
    }

    /** {@code model} remembering what it says per text, or null for null. */
    public static RegisterModel of(RegisterModel model) {
        if (model == null || model instanceof EncodingCachingRegisterModel || model instanceof CachingRegisterModel) {
            return model;
        }
        return new EncodingCachingRegisterModel(model);
    }

    /** The entry for the instruction's encoding, or null if it isn't remembered. */
    Entry entry(Instruction instruction) {
        int length = instruction.length();
        if (!instruction.isDecoded() || length <= 0 || instruction.branchTarget().isPresent()) {
            return null;
        }
        long low = instruction.encodingLow();
        long high = instruction.encodingHigh();
        long hash = (low * 0x9E3779B97F4A7C15L) ^ (high * 0xC2B2AE3D27D4EB4FL) ^ length;
        int slot = (int) (hash ^ (hash >>> 29) ^ (hash >>> 47)) & (SLOTS - 1);
        for (Entry entry; (entry = entries[slot]) != null; slot = (slot + 1) & (SLOTS - 1)) {
            if (entry.low == low && entry.high == high && entry.length == length) {
                return entry;
            }
        }
        if (size == CAPACITY) {
            return null;
        }
        size++;
        return entries[slot] = new Entry(length, low, high);
    }

    @Override
    public RegisterUsage usage(Instruction instruction) {
        Entry entry = entry(instruction);
        return entry == null ? model.usage(instruction) : entry.usage(model, instruction);
    }

    @Override
    public Set<String> addresses(Instruction instruction) {
        Entry entry = entry(instruction);
        return entry == null ? model.addresses(instruction) : entry.addresses(model, instruction);
    }

    @Override
    public List<MemoryAccess> memoryAccesses(Instruction instruction) {
        Entry entry = entry(instruction);
        return entry == null ? model.memoryAccesses(instruction) : entry.memoryAccesses(model, instruction);
    }

    @Override
    public Optional<Map.Entry<String, Address>> computedAddress(Instruction instruction) {
        Entry entry = entry(instruction);
        return entry == null ? model.computedAddress(instruction) : entry.computedAddress(model, instruction);
    }

    @Override
    public Optional<String> stackPointer() {
        return model.stackPointer();
    }
}
