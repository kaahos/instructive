package instructive.disassemble.x86;

import instructive.disassemble.Address;
import instructive.disassemble.Instruction;
import instructive.disassemble.MemoryAccess;
import instructive.disassemble.Operand.Immediate;
import instructive.disassemble.Operand.Masked;
import instructive.disassemble.Operand.Pointer;
import instructive.disassemble.Operand.Register;
import instructive.disassemble.Operand;
import instructive.disassemble.RegisterModel;
import instructive.disassemble.RegisterUsage;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Register usage of instructions decoded by {@link X86Disassembler}, worked out from
 * their mnemonic and structured operands (Intel syntax, destination first). An instruction
 * whose operands are known only as text uses nothing known.
 *
 * <p>Canonical names: {@code rax}-{@code r15} for general registers, whatever width they
 * are written at ({@code eax}, {@code ax}, {@code al} and {@code ah} are all {@code rax}),
 * {@code xmm0}-{@code xmm31} for vector registers (whether written {@code xmm},
 * {@code ymm} or {@code zmm}), and {@code k0}-{@code k7} for mask registers. The
 * instruction pointer, segment registers and x87 registers are left out.
 *
 * <p>Generally the first operand is written and read, as two-operand instructions
 * combine it with the source ({@code add rax, rbx}, {@code mulsd xmm0, xmm1}), and the
 * rest are read. The exceptions:
 * <ul>
 *   <li>moves, loads, {@code lea}, conversions to a general register, bit counts, and
 *       instructions with three or more operands (VEX and EVEX forms such as
 *       {@code vmulsd xmm0, xmm1, xmm2}, and {@code imul r, r/m, imm}) only write their
 *       destination; fused multiply-adds and other accumulating forms read it too;</li>
 *   <li>a write to an 8- or 16-bit register, a scalar {@code movss}/{@code movsd}
 *       between registers and an SSE scalar conversion only replace part of the
 *       destination, so they read it too;</li>
 *   <li>zeroing idioms ({@code xor eax, eax}, {@code pxor xmm0, xmm0}) and all-ones idioms
 *       ({@code pcmpeqd xmm0, xmm0}, which {@code Arrays.fill(long[], -1L)} compiles to) only
 *       write;</li>
 *   <li>compares and tests only read, and {@code nop}s, whatever their operands, use
 *       nothing;</li>
 *   <li>a memory destination writes memory, not registers: the address registers and
 *       sources are read, and the sources are {@link RegisterUsage#stored() stored};</li>
 *   <li>implicit operands: {@code mul}/{@code div} and friends use {@code rax} and
 *       {@code rdx}, sign extensions of {@code rax}, string instructions {@code rsi},
 *       {@code rdi}, {@code rcx} and {@code rax}, {@code cmpxchg} {@code rax}, and
 *       {@code push}, {@code pop}, {@code call}, {@code ret} and {@code leave} the stack
 *       pointer.</li>
 * </ul>
 * Condition flags are not modelled, and neither are the registers a call clobbers.
 */
public final class X86RegisterModel implements RegisterModel {

    private static final Map<String, String> GENERAL = new HashMap<>();
    // 8- and 16-bit names, whose writes keep the rest of the register.
    private static final Set<String> PARTIAL = new HashSet<>();

    static {
        String[][] legacy = {
            {"rax", "eax", "ax", "al", "ah"}, {"rbx", "ebx", "bx", "bl", "bh"}, {"rcx", "ecx", "cx", "cl", "ch"},
            {"rdx", "edx", "dx", "dl", "dh"}, {"rsi", "esi", "si", "sil"}, {"rdi", "edi", "di", "dil"},
            {"rbp", "ebp", "bp", "bpl"}, {"rsp", "esp", "sp", "spl"},
        };
        for (String[] names : legacy) {
            for (int i = 0; i < names.length; i++) {
                GENERAL.put(names[i], names[0]);
                if (i >= 2) {
                    PARTIAL.add(names[i]);
                }
            }
        }
        for (int n = 8; n < 16; n++) {
            String name = "r" + n;
            GENERAL.put(name, name);
            GENERAL.put(name + "d", name);
            GENERAL.put(name + "w", name);
            GENERAL.put(name + "b", name);
            PARTIAL.add(name + "w");
            PARTIAL.add(name + "b");
        }
    }

    // Vector registers ([xyz]mm0 to 31) by their xmm name, and masks (k0 to k7) as
    // themselves.
    private static final Map<String, String> VECTORS_AND_MASKS = vectorsAndMasks();

    private static final Set<String> READ_ONLY = Set.of(
            "cmp", "test", "bt", "ucomiss", "ucomisd", "comiss", "comisd", "vucomiss", "vucomisd", "vcomiss",
            "vcomisd", "ptest", "vptest", "kortestb", "kortestw", "kortestd", "kortestq", "ktestb", "ktestw",
            "ktestd", "ktestq", "jmp", "prefetcht0", "prefetcht1", "prefetcht2", "prefetchnta", "prefetchw",
            "clflush", "clflushopt", "clwb");
    private static final Pattern WRITE_ONLY = Pattern.compile(
            "mov|movabs|movzx|movsx|movsxd|lea|movd|movq|movaps|movapd|movups|movupd|movdqa|movdqu|movntdqa|movnti"
                    + "|movntps|movntpd|movntdq|lddqu|popcnt|lzcnt|tzcnt|cvtt?s[sd]2si|pmovmskb|movmskp[sd]|pshuf[dhl]w?"
                    + "|pextr[bwdq]|set[a-z]+|k?mov[bwdq]?|cvtdq2p[sd]|cvtp[sd]2dq|cvttp[sd]2dq|cvtps2pd|cvtpd2ps"
                    + "|sqrtp[sd]|movshdup|movsldup|movddup|pmov[sz]x[bwdq]+");
    // Three-operand and VEX/EVEX forms that accumulate into their destination.
    private static final Pattern ACCUMULATES = Pattern.compile(
            "vf(n?m(add|sub)|maddsub|msubadd)\\d+[ps][sdh]|vpdp\\w+|vpmadd52\\w+|vpternlog[dq]|vperm[ti]2\\w+"
                    + "|vpshl?dv\\w+");
    private static final Set<String> ZEROING = Set.of(
            "xor", "sub", "pxor", "xorps", "xorpd", "vpxor", "vpxord", "vpxorq", "vxorps", "vxorpd", "psubd", "psubq",
            // A register compared equal with itself is all ones, whatever it held. EVEX
            // forms write a mask register, so their operands are never all the same.
            "pcmpeqb", "pcmpeqw", "pcmpeqd", "pcmpeqq", "vpcmpeqb", "vpcmpeqw", "vpcmpeqd", "vpcmpeqq");
    private static final Pattern STRING = Pattern.compile("(movs|stos|lods|cmps|scas)[bwdq]");

    @Override
    public RegisterUsage usage(Instruction instruction) {
        if (!readable(instruction)) {
            return RegisterUsage.UNKNOWN;
        }
        String mnemonic = operation(instruction.mnemonic());
        boolean repeated = instruction.mnemonic().startsWith("rep") && instruction.mnemonic().indexOf(' ') >= 0;
        List<Operand> operands = instruction.operandList();
        Set<String> reads = new LinkedHashSet<>();
        Set<String> writes = new LinkedHashSet<>();
        Set<String> stored = new LinkedHashSet<>();

        // movsd and cmpsd are also SSE instructions; the string forms address es:[rdi].
        if (isString(mnemonic, operands)) {
            string(mnemonic.substring(0, 4), repeated, reads, writes, stored);
            return new RegisterUsage(reads, writes, stored, true);
        }
        switch (mnemonic) {
            // A multi-byte nop's memory operand is never accessed.
            case "nop" -> { }
            case "ret" -> {
                reads.add("rsp");
                writes.add("rsp");
            }
            case "call" -> {
                operands.forEach(operand -> registers(operand, reads));
                reads.add("rsp");
                writes.add("rsp");
            }
            case "push" -> {
                operands.forEach(operand -> registers(operand, reads));
                reads.add("rsp");
                writes.add("rsp");
            }
            case "pop" -> {
                destination(operands.get(0), reads, writes, false);
                reads.add("rsp");
                writes.add("rsp");
            }
            case "leave" -> {
                reads.add("rbp");
                writes.add("rbp");
                writes.add("rsp");
            }
            case "cdq", "cqo", "cwd" -> {
                reads.add("rax");
                writes.add("rdx");
            }
            case "cdqe", "cwde", "cbw" -> {
                reads.add("rax");
                writes.add("rax");
            }
            case "mul", "imul", "div", "idiv" -> {
                if (operands.size() == 1) {
                    registers(operands.get(0), reads);
                    reads.add("rax");
                    if (mnemonic.endsWith("div")) {
                        reads.add("rdx");
                    }
                    writes.add("rax");
                    writes.add("rdx");
                } else {
                    general(mnemonic, operands, reads, writes, stored);
                }
            }
            case "xchg", "xadd" -> {
                for (Operand operand : operands) {
                    registers(operand, reads);
                    if (!isMemory(operand)) {
                        registers(operand, writes);
                    }
                }
                if (isMemory(operands.get(0))) {
                    registers(operands.get(1), stored);
                }
            }
            case "cmpxchg" -> {
                operands.forEach(operand -> registers(operand, reads));
                reads.add("rax");
                writes.add("rax");
                if (isMemory(operands.get(0))) {
                    registers(operands.get(1), stored);
                } else {
                    registers(operands.get(0), writes);
                }
            }
            case "cmpxchg8b", "cmpxchg16b" -> {
                registers(operands.get(0), reads);
                reads.addAll(List.of("rax", "rdx", "rbx", "rcx"));
                writes.addAll(List.of("rax", "rdx"));
                stored.addAll(List.of("rbx", "rcx"));
            }
            case "rdtsc" -> writes.addAll(List.of("rax", "rdx"));
            case "rdtscp" -> writes.addAll(List.of("rax", "rdx", "rcx"));
            case "cpuid" -> {
                reads.addAll(List.of("rax", "rcx"));
                writes.addAll(List.of("rax", "rbx", "rcx", "rdx"));
            }
            default -> general(mnemonic, operands, reads, writes, stored);
        }
        return new RegisterUsage(reads, writes, stored, true);
    }

    // Decoded, with operands known as operands.
    private static boolean readable(Instruction instruction) {
        return instruction.isDecoded() && instruction.hasOperandList();
    }

    // The mnemonic's last word: the operation, without prefixes ("lock", "rep", "addr32").
    private static String operation(String mnemonic) {
        int space = mnemonic.lastIndexOf(' ');
        return space < 0 ? mnemonic : mnemonic.substring(space + 1);
    }

    // A string instruction: movsd and cmpsd are SSE ones too, unless they address es:[rdi].
    private boolean isString(String mnemonic, List<Operand> operands) {
        if (!stringMatcher.reset(mnemonic).matches()) {
            return false;
        }
        if (!mnemonic.equals("movsd") && !mnemonic.equals("cmpsd")) {
            return true;
        }
        for (Operand operand : operands) {
            Pointer pointer = pointer(operand);
            if (pointer != null && "es".equals(pointer.segment())) {
                return true;
            }
        }
        return false;
    }

    private void general(String mnemonic, List<Operand> operands, Set<String> reads, Set<String> writes, Set<String> stored) {
        if (operands.isEmpty() || mnemonic.startsWith("j") || READ_ONLY.contains(mnemonic)) {
            operands.forEach(operand -> registers(operand, reads));
            return;
        }
        Operand first = operands.get(0);
        if (isMemory(first)) {
            // Writes memory: everything is read, and the sources are stored.
            operands.forEach(operand -> registers(operand, reads));
            for (int i = 1; i < operands.size(); i++) {
                if (!isMemory(operands.get(i))) {
                    registerOperand(operands.get(i), stored);
                }
            }
            return;
        }
        if (zeroing(mnemonic, operands)) {
            registerOperand(first, writes);
            return;
        }
        boolean readsDestination;
        if (accumulatesMatcher.reset(mnemonic).matches()) {
            readsDestination = true;
        } else if (operands.size() >= 3 || mnemonic.startsWith("v") || writeOnlyMatcher.reset(mnemonic).matches()) {
            // Three-operand forms and VEX/EVEX write the whole destination; an SSE scalar
            // move between registers only replaces its low element.
            readsDestination = false;
        } else if ((mnemonic.equals("movsd") || mnemonic.equals("movss")) && !isMemory(operands.get(1))) {
            readsDestination = true;
        } else {
            // Two-operand forms combine the destination with the source, and SSE scalar
            // conversions, square roots and roundings write only its low element.
            readsDestination = !mnemonic.equals("movsd") && !mnemonic.equals("movss");
        }
        destination(first, reads, writes, readsDestination || mergingMask(first));
        for (int i = 1; i < operands.size(); i++) {
            registers(operands.get(i), reads);
        }
    }

    private static boolean zeroing(String mnemonic, List<Operand> operands) {
        if (!ZEROING.contains(mnemonic) || operands.size() < 2) {
            return false;
        }
        Operand register = operands.get(0);
        for (Operand operand : operands) {
            if (!same(operand, register)) {
                return false;
            }
        }
        return true;
    }

    // Whether two operands are written the same. Registers are interned; immediates are
    // written the same exactly when their values are, whether signed or not.
    private static boolean same(Operand a, Operand b) {
        if (a == b || a.equals(b)) {
            return true;
        }
        return a instanceof Immediate x && b instanceof Immediate y && x.value() == y.value() && x.value() >= 0;
    }

    // A destination register, written, and read too if it's only partly written.
    private static void destination(Operand operand, Set<String> reads, Set<String> writes, boolean readsDestination) {
        if (isMemory(operand)) {
            registers(operand, reads);
            return;
        }
        Register register = register(operand);
        String name = register == null ? null : register.canonical();
        if (name != null) {
            writes.add(name);
            if (readsDestination || PARTIAL.contains(register.name())) {
                reads.add(name);
            }
        }
        masks(operand, reads);
    }

    // Merge masking ("{k1}" without "{z}") keeps the masked-off elements of the destination.
    private static boolean mergingMask(Operand operand) {
        return operand instanceof Masked masked && !masked.zeroing();
    }

    private static void string(String operation, boolean repeated, Set<String> reads, Set<String> writes, Set<String> stored) {
        switch (operation) {
            case "movs", "cmps" -> {
                reads.addAll(List.of("rsi", "rdi"));
                writes.addAll(List.of("rsi", "rdi"));
            }
            case "stos" -> {
                reads.addAll(List.of("rdi", "rax"));
                writes.add("rdi");
                stored.add("rax");
            }
            case "lods" -> {
                reads.add("rsi");
                writes.addAll(List.of("rsi", "rax"));
            }
            default -> { // scas
                reads.addAll(List.of("rdi", "rax"));
                writes.add("rdi");
            }
        }
        if (repeated) {
            reads.add("rcx");
            writes.add("rcx");
        }
    }

    @Override
    public Set<String> addresses(Instruction instruction) {
        Set<String> addresses = new LinkedHashSet<>();
        if (readable(instruction)) {
            for (int i = 0, count = instruction.operandCount(); i < count; i++) {
                Pointer pointer = pointer(instruction.operand(i));
                if (pointer != null) {
                    add(pointer.base(), addresses);
                    add(pointer.index(), addresses);
                }
            }
        }
        return addresses;
    }

    // Instructions with a memory destination that replace it without reading it.
    private static final Pattern STORE_ONLY = Pattern.compile(
            "v?mov\\w*|set[a-z]+|v?pextr[bwdq]|v?extractps|vextract\\w+|vpmov\\w+|v?p?compress\\w+|vcvtps2ph"
                    + "|v?p?maskmov\\w*|v?p?scatter\\w+|v?stmxcsr|fn?stcw|fi?stp?|fisttp|fbstp");
    private static final Set<String> NO_ACCESS = Set.of("nop", "lea", "prefetcht0", "prefetcht1", "prefetcht2",
            "prefetchnta", "prefetchw", "clflush", "clflushopt", "clwb", "cldemote");

    // One matcher per pattern, reset for each instruction rather than built for it: a
    // Matcher allocates its group and local arrays. An instance isn't thread-safe, then.
    private final Matcher writeOnlyMatcher = WRITE_ONLY.matcher("");
    private final Matcher accumulatesMatcher = ACCUMULATES.matcher("");
    private final Matcher stringMatcher = STRING.matcher("");
    private final Matcher storeOnlyMatcher = STORE_ONLY.matcher("");

    @Override
    public List<MemoryAccess> memoryAccesses(Instruction instruction) {
        if (!readable(instruction)) {
            return List.of();
        }
        String mnemonic = operation(instruction.mnemonic());
        List<Operand> operands = instruction.operandList();
        if (NO_ACCESS.contains(mnemonic) || isString(mnemonic, operands)) {
            return List.of();
        }
        List<MemoryAccess> accesses = new ArrayList<>();
        for (int i = 0; i < operands.size(); i++) {
            Pointer pointer = pointer(operands.get(i));
            if (pointer == null) {
                continue;
            }
            // One operand: inc/dec/neg/not update it, setcc writes it, the rest (push, call,
            // mul, div) read it.
            boolean destination = i == 0 && (operands.size() > 1
                    ? !READ_ONLY.contains(mnemonic) && !mnemonic.startsWith("j")
                    : UNARY_UPDATES.contains(mnemonic) || mnemonic.startsWith("set"));
            boolean loads = !destination || !storeOnlyMatcher.reset(mnemonic).matches();
            Address address = address(pointer);
            int size = address == null ? 0 : size(pointer);
            accesses.add(new MemoryAccess(address == null ? new Address(null, null, 1, 0) : address, size, loads,
                    destination));
        }
        return accesses;
    }

    // One-operand instructions that update memory in place: inc dword ptr [rax].
    private static final Set<String> UNARY_UPDATES = Set.of("inc", "dec", "neg", "not");

    /**
     * The address of a memory operand, {@code dword ptr [rdx + 4*r9 + 0x10]}; null if it has
     * a register the model doesn't track ({@code rip}, a scaled {@code riz}), a vector index
     * (VSIB), or is a negative absolute address.
     */
    public static Address address(Pointer pointer) {
        String base = null;
        if (pointer.base() != null) {
            base = generalRegister(pointer.base());
            if (base == null) {
                return null;
            }
        }
        String index = null;
        int scale = 1;
        Register written = pointer.index();
        if (written != null) {
            boolean scaled = pointer.scale() != 1 || pointer.base() == null;
            if (written == X86Registers.RIZ) {
                // An empty SIB index, which the model reads only when unscaled, and only in
                // 64-bit addresses.
                if (scaled) {
                    return null;
                }
            } else {
                index = generalRegister(written);
                if (index == null) {
                    return null;
                }
                scale = pointer.scale();
            }
        }
        long displacement = pointer.displacement();
        if (pointer.base() == null && pointer.index() == null && displacement < 0) {
            return null;
        }
        return new Address(base, index, scale, displacement);
    }

    // A general register's canonical name, or null for any other register.
    private static String generalRegister(Register register) {
        return X86Registers.isGeneral(register) ? register.canonical() : null;
    }

    private static int size(Pointer pointer) {
        return pointer.size() == 6 ? 0 : pointer.size();
    }

    @Override
    public Optional<Map.Entry<String, Address>> computedAddress(Instruction instruction) {
        if (!readable(instruction) || instruction.operandCount() != 2 || !isAddressRegister(instruction.operand(0))) {
            return Optional.empty();
        }
        String destination = ((Register) instruction.operand(0)).name();
        Operand source = instruction.operand(1);
        return switch (instruction.mnemonic()) {
            case "lea" -> source instanceof Pointer pointer
                    ? Optional.ofNullable(address(pointer)).filter(address -> address.base() != null)
                            .map(address -> Map.entry(destination, address))
                    : Optional.empty();
            case "mov" -> isAddressRegister(source)
                    ? Optional.of(Map.entry(destination, Address.of(((Register) source).name(), 0))) : Optional.empty();
            default -> Optional.empty();
        };
    }

    // A 64-bit general register, as an address is held in.
    private static boolean isAddressRegister(Operand operand) {
        return X86Registers.isWide(operand);
    }

    @Override
    public Optional<String> stackPointer() {
        return Optional.of("rsp");
    }

    /**
     * The canonical name of a register as written in an operand ({@code r10d} is
     * {@code r10}, {@code ymm3} is {@code xmm3}), or null if it isn't a register this
     * model tracks.
     */
    public static String canonical(String register) {
        String general = GENERAL.get(register);
        if (general != null) {
            return general;
        }
        return VECTORS_AND_MASKS.get(register);
    }

    private static Map<String, String> vectorsAndMasks() {
        Map<String, String> names = new HashMap<>();
        for (int i = 0; i < 32; i++) {
            for (String prefix : new String[] {"xmm", "ymm", "zmm"}) {
                names.put(prefix + i, "xmm" + i);
            }
        }
        for (int i = 0; i < 8; i++) {
            names.put("k" + i, "k" + i);
        }
        return Map.copyOf(names);
    }

    /** Whether an operand addresses memory: a {@link Pointer}, masked or not. */
    public static boolean isMemory(Operand operand) {
        return pointer(operand) != null;
    }

    /** The operand's memory operand, masked or not, or null. */
    public static Pointer pointer(Operand operand) {
        if (operand instanceof Pointer pointer) {
            return pointer;
        }
        return operand instanceof Masked masked && masked.operand() instanceof Pointer pointer ? pointer : null;
    }

    /** The operand's register, masked or not, or null. */
    public static Register register(Operand operand) {
        if (operand instanceof Register register) {
            return register;
        }
        return operand instanceof Masked masked && masked.operand() instanceof Register register ? register : null;
    }

    private static void add(Register register, Set<String> into) {
        if (register != null && register.canonical() != null) {
            into.add(register.canonical());
        }
    }

    // Every register named in an operand: address registers, masks, the register itself.
    private static void registers(Operand operand, Set<String> into) {
        if (operand instanceof Register register) {
            add(register, into);
        } else if (operand instanceof Pointer pointer) {
            add(pointer.base(), into);
            add(pointer.index(), into);
        } else if (operand instanceof Masked masked) {
            if (masked.operand() != null) {
                registers(masked.operand(), into);
            }
            add(masked.mask(), into);
        }
    }

    // A register operand's register, leaving out its mask.
    private static void registerOperand(Operand operand, Set<String> into) {
        add(register(operand), into);
    }

    private static void masks(Operand operand, Set<String> into) {
        if (operand instanceof Masked masked) {
            add(masked.mask(), into);
        }
    }
}
