package instructive.analyse;

import instructive.analyse.aarch64.Aarch64CardMarkModel;
import instructive.analyse.x86.X86CardMarkModel;
import instructive.disassemble.Instruction;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * The instructions of one architecture that make up the card-marking store barriers of the
 * Serial and Parallel collectors and G1's post-barrier, as {@link CardMarkRule} and
 * {@link G1PostBarrierRule} need to know them. After a
 * reference is stored into an object, C2 marks the object's card dirty: it shifts the
 * store's address right by the card shift (9 for the default 512-byte cards; 7 to 10 with
 * {@code -XX:GCCardSizeInBytes}), adds the card table's base, and stores a zero byte there.
 * With {@code -XX:+UseCondCardMark} it first loads the card and skips the store if it is
 * already dirty. Registers are named canonically, as the architecture's
 * {@link instructive.disassemble.RegisterModel} names them.
 */
public interface CardMarkModel {

    /** What an instruction contributes to a card mark. */
    sealed interface Operation permits CardIndex, CardStore, CardCheck, Compare, Xor, RegionShift, Fence, Add, Move {}

    /**
     * Shifts an address right by a card shift: the card's index in the table.
     *
     * @param source the register shifted
     * @param shift  the shift, 7 to 10
     */
    record CardIndex(String source, int shift) implements Operation {}

    /**
     * Stores a zero byte: dirties a card.
     *
     * @param address the registers addressing the byte
     */
    record CardStore(List<String> address) implements Operation {
        public CardStore {
            address = List.copyOf(address);
        }
    }

    /**
     * Loads or compares a byte in memory: checks a card. With {@code -XX:+UseCondCardMark}
     * the card is compared with 0, dirty; G1 compares it with 2, its young card value,
     * which is how its post-barrier is told apart.
     *
     * @param address      the registers addressing the byte
     * @param comparedWith the value it's compared with, if this instruction compares it
     *                     (x86's {@code cmp byte ptr [rax], 0x0}); empty for a load
     */
    record CardCheck(List<String> address, OptionalLong comparedWith) implements Operation {
        public CardCheck {
            address = List.copyOf(address);
        }
    }

    /**
     * Compares a register with an immediate, as AArch64 does with a loaded card
     * ({@code cmp w13, #0x2}).
     *
     * @param register the register compared
     * @param value    the immediate
     */
    record Compare(String register, long value) implements Operation {}

    /**
     * XORs two registers: G1's post-barrier XORs a store's address with the new value to
     * see whether the store crosses regions.
     *
     * @param sources the registers XORed
     */
    record Xor(List<String> sources) implements Operation {
        public Xor {
            sources = List.copyOf(sources);
        }
    }

    /**
     * Shifts right by a G1 region size's logarithm, 20 to 29 (1 MiB to 512 MiB regions):
     * whether the XORed address and value are in different regions.
     *
     * @param source the register shifted
     * @param shift  the shift
     */
    record RegionShift(String source, int shift) implements Operation {}

    /** A full fence: G1's post-barrier orders the store before reloading the card. */
    record Fence() implements Operation {}

    /**
     * Adds registers or an immediate: the table's base to an index, or an offset to an
     * address.
     *
     * @param sources the registers read
     */
    record Add(List<String> sources) implements Operation {
        public Add {
            sources = List.copyOf(sources);
        }
    }

    /** Copies a register to another unchanged. */
    record Move(String source) implements Operation {}

    /** What {@code instruction} contributes to a card mark, or empty if nothing. */
    Optional<Operation> describe(Instruction instruction);

    /** The model for an {@code os.arch} value, if there is one. */
    static Optional<CardMarkModel> forArchitecture(String arch) {
        return switch (arch.toLowerCase(Locale.ROOT)) {
            case "aarch64", "arm64" -> Optional.of(new Aarch64CardMarkModel());
            case "amd64", "x86_64" -> Optional.of(new X86CardMarkModel());
            default -> Optional.empty();
        };
    }
}
