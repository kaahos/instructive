package instructive.disassemble.aarch64;

import instructive.disassemble.Address;
import instructive.disassemble.Instruction;
import instructive.disassemble.MemoryAccess;
import instructive.disassemble.Operand;
import instructive.disassemble.Operand.Immediate;
import instructive.disassemble.Operand.Memory;
import instructive.disassemble.Operand.Register;
import instructive.disassemble.Operand.RegisterList;
import instructive.disassemble.Operand.Shift;
import instructive.disassemble.RegisterModel;
import instructive.disassemble.RegisterSets;
import instructive.disassemble.RegisterUsage;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Register usage of instructions decoded by {@link Aarch64Disassembler}, worked out from
 * their mnemonic and operands.
 *
 * <p>Canonical names: {@code x0}-{@code x30} for general registers (whether written
 * {@code w} or {@code x}), {@code sp} for the stack pointer, {@code v0}-{@code v31}
 * for floating point, SIMD and SVE vector registers (whether written {@code b},
 * {@code h}, {@code s}, {@code d}, {@code q}, {@code v} or {@code z}, which overlap), and
 * {@code p0}-{@code p15} for SVE predicates (also written {@code pn}). The zero register
 * is left out.
 *
 * <p>It reads the decoder's {@link Operand}s, never text: an instruction known only as text
 * (made by hand, as some tests do) uses no registers it knows of.
 *
 * <p>Generally the first operand is written and the rest are read. The exceptions:
 * <ul>
 *   <li>compares, tests, conditional branches on a register, indirect branches, stores,
 *       prefetches and system register writes only read;</li>
 *   <li>loads write their destination(s) and read the address registers;</li>
 *   <li>pre- and post-indexed memory operands (by an immediate or a register) also write
 *       their base register;</li>
 *   <li>{@code movk}, {@code bfi} and {@code bfxil} read the destination too, since they
 *       only replace some of its bits, and so do the Advanced SIMD instructions that
 *       write one lane ({@code mov v0.s[1], w1}, {@code ld1 { v0.s }[1], [x0]}) or the
 *       high half ({@code xtn2}, {@code shrn2} and the other narrowing forms), or
 *       accumulate into the destination ({@code mla}, {@code fmla}, {@code bsl},
 *       {@code sdot}, {@code tbx}, {@code aese}, the SHA instructions...);</li>
 *   <li>atomics: {@code ldadd}/{@code swp} and friends read the operand register and write
 *       the loaded value, compare-and-swap reads both and writes back the comparison
 *       register, and store-exclusive writes its status register;</li>
 *   <li>{@code bl} and {@code blr} write the link register, {@code x30}, and {@code ret}
 *       reads it;</li>
 *   <li>SVE: merging predication ({@code p0/m}) keeps the destination's inactive elements,
 *       so it reads the destination; element and predicate counts ({@code incb},
 *       {@code sqdecw}, {@code incp}...) and {@code insr} read it too; {@code ptest} only
 *       reads; a store's governing predicate is read, not stored.</li>
 * </ul>
 * Condition flags are not modelled.
 *
 * <p>An instance reuses its scratch sets from call to call, so it must not be used by more
 * than one thread at a time.
 */
public final class Aarch64RegisterModel implements RegisterModel {

    private static final Set<String> READ_ONLY = Set.of(
            "cmp", "cmn", "tst", "ccmp", "ccmn", "fcmp", "fcmpe", "fccmp", "fccmpe", "cbz", "cbnz", "tbz", "tbnz", "br", "prfm",
            "prfum", "msr", "dc", "ic", "sys", "ptest");
    private static final Set<String> READ_MODIFY_WRITE = Set.of(
            "movk", "bfi", "bfxil",
            "mla", "mls", "fmla", "fmls", "bsl", "bit", "bif", "sli", "sri", "ssra", "usra", "srsra", "ursra",
            "saba", "uaba", "sabal", "sabal2", "uabal", "uabal2", "sadalp", "uadalp", "smlal", "smlal2", "smlsl",
            "smlsl2", "umlal", "umlal2", "umlsl", "umlsl2", "sqdmlal", "sqdmlal2", "sqdmlsl", "sqdmlsl2", "sqrdmlah",
            "sqrdmlsh", "suqadd", "usqadd", "sdot", "udot", "usdot", "sudot", "smmla", "ummla", "usmmla", "fmlal",
            "fmlal2", "fmlsl", "fmlsl2", "fcmla", "bfdot", "bfmmla", "bfmlalb", "bfmlalt", "tbx", "aese", "aesd",
            "sha1c", "sha1p", "sha1m", "sha1su0", "sha1su1", "sha256h", "sha256h2", "sha256su0", "sha256su1",
            "sha512h", "sha512h2", "sha512su0", "sha512su1", "insr");
    private static final Pattern ATOMIC_LOAD = Pattern.compile("ld(add|clr|eor|set|smax|smin|umax|umin)(a|l|al)?[bh]?");
    private static final Pattern ATOMIC_STORE = Pattern.compile("st(add|clr|eor|set|smax|smin|umax|umin)l?[bh]?");
    private static final Pattern SWAP = Pattern.compile("swp(a|l|al)?[bh]?");
    private static final Pattern COMPARE_AND_SWAP = Pattern.compile("cas(a|l|al)?[bh]?");
    private static final Pattern STORE_EXCLUSIVE = Pattern.compile("stl?xr[bh]?");
    // Narrowing into the high half of the destination, keeping the low half.
    private static final Pattern NARROW_HIGH = Pattern.compile(
            "(sq|uq)?xtn2|sqxtun2|r?(add|sub)hn2|(sq|uq)?r?shrn2|sqr?shrun2|b?fcvtx?n2");
    // SVE counts added to or subtracted from the destination.
    private static final Pattern COUNT_UPDATE = Pattern.compile("(sq|uq)?(inc|dec)[bhwdp]");
    private static final Set<String> LOAD_PAIRS = Set.of("ldp", "ldnp", "ldpsw");

    // What the mnemonic patterns say of a mnemonic, as bits: matched once per mnemonic.
    private static final int ATOMIC_LOAD_KIND = 1;
    private static final int ATOMIC_STORE_KIND = 1 << 1;
    private static final int SWAP_KIND = 1 << 2;
    private static final int COMPARE_AND_SWAP_KIND = 1 << 3;
    private static final int STORE_EXCLUSIVE_KIND = 1 << 4;
    private static final int NARROW_HIGH_KIND = 1 << 5;
    private static final int COUNT_UPDATE_KIND = 1 << 6;
    private final Map<String, Integer> kinds = new HashMap<>();

    // Where usage() and addresses() build their sets, reused: like kinds, they make an
    // instance single-threaded.
    private final RegisterSets.Builder readsScratch = new RegisterSets.Builder();
    private final RegisterSets.Builder writesScratch = new RegisterSets.Builder();
    private final RegisterSets.Builder storedScratch = new RegisterSets.Builder();
    private final RegisterSets.Builder addressesScratch = new RegisterSets.Builder();

    private int kinds(String mnemonic) {
        return kinds.computeIfAbsent(mnemonic, m -> (ATOMIC_LOAD.matcher(m).matches() ? ATOMIC_LOAD_KIND : 0)
                | (ATOMIC_STORE.matcher(m).matches() ? ATOMIC_STORE_KIND : 0)
                | (SWAP.matcher(m).matches() ? SWAP_KIND : 0)
                | (COMPARE_AND_SWAP.matcher(m).matches() ? COMPARE_AND_SWAP_KIND : 0)
                | (STORE_EXCLUSIVE.matcher(m).matches() ? STORE_EXCLUSIVE_KIND : 0)
                | (NARROW_HIGH.matcher(m).matches() ? NARROW_HIGH_KIND : 0)
                | (COUNT_UPDATE.matcher(m).matches() ? COUNT_UPDATE_KIND : 0));
    }

    // Whether the model can read the instruction: decoded, with its operands as Operands
    // (an instruction made from text, as some tests make, has only its text).
    private static boolean readable(Instruction instruction) {
        return instruction.isDecoded() && instruction.hasOperandList();
    }

    @Override
    public RegisterUsage usage(Instruction instruction) {
        if (!readable(instruction)) {
            return RegisterUsage.UNKNOWN;
        }
        String mnemonic = instruction.mnemonic();
        int count = instruction.operandCount();
        int kind = kinds(mnemonic);
        // Built in this model's scratch sets, then frozen: small, ordered and immutable.
        RegisterSets.Builder reads = readsScratch;
        RegisterSets.Builder writes = writesScratch;
        RegisterSets.Builder stored = storedScratch;
        reads.clear();
        writes.clear();
        stored.clear();
        int memory = memoryOperand(instruction);

        switch (mnemonic) {
            case "bl" -> writes.add("x30");
            case "blr" -> {
                registers(instruction.operand(0), reads);
                writes.add("x30");
            }
            case "ret" -> {
                if (count == 0) {
                    reads.add("x30");
                } else {
                    registers(instruction.operand(0), reads);
                }
            }
            case "mrs" -> registers(instruction.operand(0), writes);
            default -> {
                if (READ_ONLY.contains(mnemonic)) {
                    all(instruction, reads);
                } else if ((kind & ATOMIC_STORE_KIND) != 0) {
                    all(instruction, reads);
                    registers(instruction.operand(0), stored);
                } else if ((kind & (ATOMIC_LOAD_KIND | SWAP_KIND)) != 0) {
                    registers(instruction.operand(0), reads);
                    registers(instruction.operand(2), reads);
                    registers(instruction.operand(1), writes);
                    registers(instruction.operand(0), stored);
                } else if ((kind & COMPARE_AND_SWAP_KIND) != 0) {
                    all(instruction, reads);
                    registers(instruction.operand(0), writes);
                    // The new value; a pair (casp) stores the second pair.
                    for (int i = memory / 2; i < memory; i++) {
                        registers(instruction.operand(i), stored);
                    }
                } else if ((kind & STORE_EXCLUSIVE_KIND) != 0) {
                    registers(instruction.operand(0), writes);
                    for (int i = 1; i < count; i++) {
                        registers(instruction.operand(i), reads);
                        if (i < memory) {
                            registers(instruction.operand(i), stored);
                        }
                    }
                } else if (mnemonic.startsWith("ld")) {
                    int destinations = LOAD_PAIRS.contains(mnemonic) ? 2 : 1;
                    for (int i = 0; i < count; i++) {
                        registers(instruction.operand(i), i < destinations ? writes : reads);
                    }
                    if (lane(instruction.operand(0)) || merging(instruction)) {
                        registers(instruction.operand(0), reads);
                    }
                } else if (mnemonic.startsWith("st")) {
                    all(instruction, reads);
                    // The operands before the address are the data.
                    for (int i = 0; i < memory; i++) {
                        // Not an SVE store's governing predicate ("st1w { z0.s }, p0, [x0]").
                        if (i == 0 || !isPredicate(instruction.operand(i))) {
                            registers(instruction.operand(i), stored);
                        }
                    }
                } else if (!mnemonic.equals("b") && !mnemonic.startsWith("b.") && count > 0) {
                    // b, b.cond, and anything without operands (hints, barriers) use none.
                    registers(instruction.operand(0), writes);
                    if (READ_MODIFY_WRITE.contains(mnemonic) || (kind & NARROW_HIGH_KIND) != 0
                            || lane(instruction.operand(0)) || (kind & COUNT_UPDATE_KIND) != 0 || merging(instruction)) {
                        registers(instruction.operand(0), reads);
                    }
                    for (int i = 1; i < count; i++) {
                        registers(instruction.operand(i), reads);
                    }
                }
            }
        }
        if (memory >= 0 && writesBack(instruction, memory)) {
            String base = ((Memory) instruction.operand(memory)).base().canonical();
            if (base != null) {
                writes.add(base);
            }
        }
        return new RegisterUsage(reads.freeze(), writes.freeze(), stored.freeze(), true);
    }

    private static void all(Instruction instruction, RegisterSets.Builder into) {
        for (int i = 0, count = instruction.operandCount(); i < count; i++) {
            registers(instruction.operand(i), into);
        }
    }

    // Pre-indexed ([xn, #imm]!) or post-indexed ([xn], #imm or [xn], xm) addressing updates
    // the base: nothing else follows a memory operand.
    private static boolean writesBack(Instruction instruction, int memory) {
        return ((Memory) instruction.operand(memory)).preIndexed() || memory + 1 < instruction.operandCount();
    }

    // SVE merging predication: inactive elements of the destination are kept.
    private static boolean merging(Instruction instruction) {
        for (int i = 0, count = instruction.operandCount(); i < count; i++) {
            if (instruction.operand(i) instanceof Register register && register.suffix().endsWith("/m")) {
                return true;
            }
        }
        return false;
    }

    // A single lane of a vector register: "v0.s[1]", "{ v0.s, v1.s }[1]".
    private static boolean lane(Operand operand) {
        return operand instanceof Register register ? register.lane() >= 0
                : operand instanceof RegisterList list && list.lane() >= 0;
    }

    private static boolean isPredicate(Operand operand) {
        return operand instanceof Register register && register.bank() == 'p';
    }

    private static int memoryOperand(Instruction instruction) {
        for (int i = 0, count = instruction.operandCount(); i < count; i++) {
            if (instruction.operand(i) instanceof Memory) {
                return i;
            }
        }
        return -1;
    }

    @Override
    public Set<String> addresses(Instruction instruction) {
        RegisterSets.Builder addresses = addressesScratch;
        addresses.clear();
        if (readable(instruction)) {
            for (int i = 0, count = instruction.operandCount(); i < count; i++) {
                if (instruction.operand(i) instanceof Memory memory) {
                    registers(memory, addresses);
                }
            }
        }
        return addresses.freeze();
    }

    private static final Set<String> PAIRS = Set.of("ldp", "ldnp", "ldpsw", "stp", "stnp", "ldxp", "ldaxp", "stxp",
            "stlxp", "casp", "caspa", "caspl", "caspal");

    // An immediate's value, if it is an integer written in hex or decimal ("#0x10", "#-0x8",
    // "#16"); null for anything else (a floating point value, a register).
    private static Long integer(Operand operand) {
        if (operand instanceof Immediate immediate) {
            Immediate.Format format = immediate.format();
            if (format == Immediate.HEX || format == Immediate.SIGNED_HEX || format == Immediate.DECIMAL) {
                return immediate.value();
            }
        }
        return null;
    }

    // The scale of an index's shift or extension, "lsl #3", "sxtw #2", "uxtw" (1); 0 for
    // anything else.
    private static int scale(Operand operand) {
        if (!(operand instanceof Shift shift)) {
            return 0;
        }
        String operation = shift.operation();
        boolean extend = operation.equals("sxtw") || operation.equals("uxtw") || operation.equals("sxtx")
                || operation.equals("uxtx");
        if (shift.amount() == null) {
            return extend ? 1 : 0;
        }
        long amount = shift.amount().value();
        return (extend || operation.equals("lsl")) && amount >= 0 && amount <= 9 ? 1 << amount : 0;
    }

    @Override
    public List<MemoryAccess> memoryAccesses(Instruction instruction) {
        if (!readable(instruction)) {
            return List.of();
        }
        String mnemonic = instruction.mnemonic();
        int memory = memoryOperand(instruction);
        if (memory < 0 || mnemonic.startsWith("prf")) {
            return List.of();
        }
        boolean loads;
        boolean stores;
        // The first register holding data, and how many do.
        int data = 0;
        int kind = kinds(mnemonic);
        if ((kind & (ATOMIC_STORE_KIND | ATOMIC_LOAD_KIND | SWAP_KIND | COMPARE_AND_SWAP_KIND)) != 0) {
            loads = true;
            stores = true;
        } else if ((kind & STORE_EXCLUSIVE_KIND) != 0 || mnemonic.startsWith("stlxp") || mnemonic.startsWith("stxp")) {
            loads = false;
            stores = true;
            data = 1;
        } else if (mnemonic.startsWith("ld")) {
            loads = true;
            stores = false;
        } else if (mnemonic.startsWith("st")) {
            loads = false;
            stores = true;
        } else {
            return List.of();
        }
        Address address = address((Memory) instruction.operand(memory), memory + 1 < instruction.operandCount());
        int size = address == null || data >= memory ? 0 : size(mnemonic, instruction.operand(data));
        if (PAIRS.contains(mnemonic)) {
            size *= 2;
        }
        if (address == null) {
            address = new Address(null, null, 1, 0);
            size = 0;
        }
        return List.of(new MemoryAccess(address, size, loads, stores));
    }

    // The address of a memory operand, "[x13, #0x10]"; a post-indexed one's ("[x1], #0x8")
    // is the base itself. Null for a vector-length multiple ("[x0, #1, mul vl]") or a vector
    // base or index (SVE gathers).
    private static Address address(Memory memory, boolean postIndexed) {
        String base = plain(memory.base());
        if (base == null || base.startsWith("v") || memory.extend() instanceof Shift shift
                && shift.operation().equals("mul vl")) {
            return null;
        }
        Operand offset = memory.offset();
        if (offset == null) {
            return Address.of(base, 0);
        }
        Long immediate = integer(offset);
        if (immediate != null) {
            return Address.of(base, postIndexed ? 0 : immediate);
        }
        String index = plain(offset);
        if (index == null || index.startsWith("v")) {
            return null;
        }
        int scale = 1;
        if (memory.extend() != null) {
            scale = scale(memory.extend());
            if (scale == 0) {
                return null;
            }
        }
        return new Address(base, index, scale, 0);
    }

    // The bytes one register of a load or store moves: from the mnemonic's size suffix,
    // else the register's width. 0 for vectors and structures, whose length varies.
    private static int size(String mnemonic, Operand register) {
        char first = register instanceof Register r ? r.name().charAt(0)
                : register instanceof RegisterList ? '{' : firstChar(register);
        if (first == 0 || "{vzp".indexOf(first) >= 0) {
            return 0;
        }
        if (mnemonic.endsWith("sw")) {
            return 4;
        }
        if (mnemonic.endsWith("b")) {
            return 1;
        }
        if (mnemonic.endsWith("h")) {
            return 2;
        }
        return switch (first) {
            case 'b' -> 1;
            case 'h' -> 2;
            case 'w', 's' -> 4;
            case 'x', 'd' -> 8;
            case 'q' -> 16;
            default -> 0;
        };
    }

    private static char firstChar(Operand operand) {
        String text = operand.text();
        return text.isEmpty() ? 0 : text.charAt(0);
    }

    @Override
    public Optional<Map.Entry<String, Address>> computedAddress(Instruction instruction) {
        if (!readable(instruction)) {
            return Optional.empty();
        }
        String mnemonic = instruction.mnemonic();
        int count = instruction.operandCount();
        if (count < 2 || !isAddressRegister(instruction.operand(0)) || !isAddressRegister(instruction.operand(1))) {
            return Optional.empty();
        }
        String destination = ((Register) instruction.operand(0)).canonical();
        String base = ((Register) instruction.operand(1)).canonical();
        if (mnemonic.equals("mov") && count == 2) {
            return Optional.of(Map.entry(destination, Address.of(base, 0)));
        }
        if ((!mnemonic.equals("add") && !mnemonic.equals("sub")) || count < 3) {
            return Optional.empty();
        }
        Long immediate = integer(instruction.operand(2));
        if (immediate != null) {
            long value = immediate;
            if (count == 4) {
                if (!(instruction.operand(3) instanceof Shift shift && shift.operation().equals("lsl")
                        && shift.amount() != null && shift.amount().value() == 12)) {
                    return Optional.empty();
                }
                value <<= 12;
            }
            return Optional.of(Map.entry(destination, Address.of(base, mnemonic.equals("sub") ? -value : value)));
        }
        String index = plain(instruction.operand(2));
        if (!mnemonic.equals("add") || index == null || index.startsWith("v") || index.startsWith("p")) {
            return Optional.empty();
        }
        int scale = 1;
        if (count == 4) {
            scale = scale(instruction.operand(3));
            if (scale == 0) {
                return Optional.empty();
            }
        } else if (((Register) instruction.operand(2)).bank() == 'w') {
            return Optional.empty();
        }
        return Optional.of(Map.entry(destination, new Address(base, index, scale, 0)));
    }

    // A 64-bit general register or the stack pointer: what an address is held in.
    private static boolean isAddressRegister(Operand operand) {
        return operand instanceof Register register && register.bank() == 'x' && register.canonical() != null
                && register.suffix().isEmpty();
    }

    @Override
    public Optional<String> stackPointer() {
        return Optional.of("sp");
    }

    // The canonical name of a register written plainly, with no arrangement, lane or
    // predication; null for anything else or the zero register.
    private static String plain(Operand operand) {
        return operand instanceof Register register && register.suffix().isEmpty() ? register.canonical() : null;
    }

    // Adds the canonical names of the registers in `operand` to `into`: a register, the
    // registers of a list, a memory operand's base and index register.
    private static void registers(Operand operand, Set<String> into) {
        if (operand instanceof Register register) {
            String name = register.canonical();
            if (name != null) {
                into.add(name);
            }
        } else if (operand instanceof Memory memory) {
            registers(memory.base(), into);
            if (memory.offset() instanceof Register index) {
                registers(index, into);
            }
        } else if (operand instanceof RegisterList list) {
            for (Register register : list.registers()) {
                registers(register, into);
            }
        }
    }
}
