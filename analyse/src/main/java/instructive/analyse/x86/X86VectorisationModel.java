package instructive.analyse.x86;

import instructive.analyse.VectorisationModel;
import instructive.disassemble.Instruction;
import instructive.disassemble.InstructionKind;
import instructive.disassemble.Operand.Pointer;
import instructive.disassemble.x86.X86RegisterModel;
import instructive.disassemble.x86.X86Registers;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@link VectorisationModel} for x86-64, over {@link instructive.disassemble.x86.X86Disassembler}'s
 * Intel syntax and {@link X86RegisterModel}'s register names.
 *
 * <p>Operations with an SSE or AVX equivalent: scalar floating-point arithmetic, fused
 * multiply-adds and conversions (SSE and VEX forms), and integer add, subtract, logic,
 * shifts, extensions, {@code lea} and multiplies. Multiplies only on 32-bit registers and
 * narrower: a 64-bit multiply needs AVX-512DQ. An operand in memory, as x86 folds loads
 * into arithmetic ({@code mulsd xmm3, qword ptr [r11 + 8*r14 + 0x10]}), is a load of one
 * element; a RIP-relative one is a constant. A two-operand instruction's destination is
 * also its first source, and an integer operation on memory
 * ({@code add dword ptr [rcx + 4*rdi + 0x10], edx}) is an {@link Update} of the element.
 * Memory addressed from {@code rsp} is a {@link StackSlot}: a {@code mov} to it spills a
 * register, a {@code mov} from it, or an operation reading it, reloads one. Reductions
 * are {@code add}, {@code and}, {@code or}, {@code xor} and two-operand {@code imul} of 32
 * bits or less, of two general registers or a register and memory.
 *
 * <p>A loop is vectorised if an instruction uses a {@code ymm} or {@code zmm} register,
 * accesses a whole vector in memory ({@code xmmword ptr}...), or is a packed operation on
 * {@code xmm} registers. Moves between registers ({@code movapd xmm3, xmm0},
 * {@code movq r11, xmm2}, which C2 uses for scalars and spills) and zeroing idioms
 * ({@code pxor xmm0, xmm0}) aren't.
 */
public final class X86VectorisationModel implements VectorisationModel {

    private static final Set<String> LOAD_MOVES = Set.of(
            "mov", "movzx", "movsx", "movsxd", "movsd", "movss", "vmovsd", "vmovss", "movq", "movd", "vmovq", "vmovd");
    private static final Set<String> STORE_MOVES = Set.of(
            "mov", "movsd", "movss", "vmovsd", "vmovss", "movq", "movd", "vmovq", "vmovd");
    private static final Set<String> REGISTER_MOVES = Set.of(
            "mov", "movapd", "movaps", "movsd", "movss", "vmovapd", "vmovaps", "movq", "movd", "vmovq", "vmovd",
            "movdqa", "movdqu", "vmovdqa", "vmovdqu", "movupd", "movups", "vmovupd", "vmovups");
    private static final Pattern FLOATING_POINT = Pattern.compile(
            "v?(add|sub|mul|div|sqrt|min|max)s[sd]|vf(n?m(add|sub))(132|213|231)s[sd]"
                    + "|v?cvtsi2s[sd]|v?cvts[sd]2s[sd]|v?cvtts[sd]2si");
    private static final Set<String> INTEGER = Set.of(
            "add", "sub", "and", "or", "xor", "neg", "not", "shl", "sal", "shr", "sar", "inc", "dec", "imul", "lea",
            "andn", "movzx", "movsx", "movsxd");
    // Integer operations x86 can apply to memory in place.
    private static final Set<String> UPDATES = Set.of(
            "add", "sub", "and", "or", "xor", "neg", "not", "shl", "sal", "shr", "sar", "inc", "dec");
    // Computing instructions that only write their destination.
    private static final Pattern WRITE_ONLY = Pattern.compile("lea|movzx|movsx|movsxd|v.*|andn|v?cvt.*");
    private static final Set<String> REDUCTIONS = Set.of("add", "and", "or", "xor", "imul");
    private static final Set<String> ZEROING = Set.of(
            "pxor", "xorps", "xorpd", "vpxor", "vpxord", "vpxorq", "vxorps", "vxorpd");

    // One matcher per pattern, reset for each instruction rather than built for it: a
    // Matcher allocates its group and local arrays. An instance isn't thread-safe, then;
    // each Analysis has its own.
    private final Matcher floatingPointMatcher = FLOATING_POINT.matcher("");
    private final Matcher writeOnlyMatcher = WRITE_ONLY.matcher("");

    @Override
    public Optional<Operation> describe(Instruction instruction) {
        if (!instruction.isDecoded() || !instruction.hasOperandList() || instruction.mnemonic().contains(" ")
                || X86Operands.hasBrace(instruction) || X86Operands.isWide(instruction)) {
            return Optional.empty();
        }
        String mnemonic = instruction.mnemonic();
        List<instructive.disassemble.Operand> operands = instruction.operandList();
        if (operands.isEmpty()) {
            return Optional.empty();
        }
        instructive.disassemble.Operand first = operands.get(0);
        if (operands.size() == 2) {
            instructive.disassemble.Operand second = operands.get(1);
            if (X86RegisterModel.isMemory(first) && STORE_MOVES.contains(mnemonic)) {
                Optional<Operand> to = memory(first, mnemonic);
                String register = X86Registers.canonical(second);
                if (to.isPresent() && to.get() instanceof StackSlot slot && register != null) {
                    return Optional.of(new Spill(register, slot));
                }
                return to.isPresent() && to.get() instanceof Memory memory && register != null
                        ? Optional.of(new Store(register, memory)) : Optional.empty();
            }
            if (X86RegisterModel.isMemory(second) && LOAD_MOVES.contains(mnemonic)) {
                Optional<Operand> from = memory(second, mnemonic);
                if (from.isPresent() && from.get() instanceof Memory memory) {
                    return Optional.of(new Load(memory));
                }
                if (from.isPresent() && from.get() instanceof StackSlot slot) {
                    return Optional.of(new Reload(slot));
                }
                // A constant, loaded each iteration.
                return from.map(constant -> new Compute(((Constant) constant).shape(), List.of()));
            }
            String target = X86Registers.canonical(first);
            String source = X86Registers.canonical(second);
            if (REGISTER_MOVES.contains(mnemonic) && target != null && source != null) {
                return Optional.of(new Move(source));
            }
        }
        if (X86RegisterModel.isMemory(first)) {
            return update(mnemonic, operands);
        }
        if (X86Registers.canonical(first) == null) {
            return Optional.empty();
        }
        boolean integer = INTEGER.contains(mnemonic);
        if (!integer && !floatingPointMatcher.reset(mnemonic).matches()) {
            return Optional.empty();
        }
        String width = width((instructive.disassemble.Operand.Register) first);
        if (mnemonic.equals("imul") && width.equals("q")) {
            return Optional.empty();
        }
        // The destination replaced by its width, each source by "_".
        List<Operand> sources = new ArrayList<>();
        StringBuilder shape = new StringBuilder(mnemonic).append(' ').append(width);
        // Fused multiply-adds accumulate into the destination.
        boolean readsDestination = mnemonic.startsWith("vf")
                || (!writeOnlyMatcher.reset(mnemonic).matches() && !(mnemonic.equals("imul") && operands.size() == 3));
        if (readsDestination) {
            sources.add(new Register(X86Registers.canonical(first)));
            shape.append(" _");
        }
        for (int i = 1; i < operands.size(); i++) {
            instructive.disassemble.Operand operand = operands.get(i);
            shape.append(", ");
            if (mnemonic.equals("lea")) {
                // An address computed, not loaded: its registers are the sources.
                if (!(operand instanceof Pointer address) || address.segment() != null
                        || address.base() != null && address.base().canonical() == null
                        || address.index() != null && address.index().canonical() == null) {
                    if (operand instanceof Pointer) {
                        return Optional.empty();
                    }
                    operand.appendTo(shape);
                    continue;
                }
                if (address.base() != null) {
                    sources.add(new Register(address.base().canonical()));
                }
                if (address.index() != null) {
                    sources.add(new Register(address.index().canonical()));
                }
                shape.append(Pointer.sizeName(address.size()));
                address.appendAddress(shape, true);
                shape.append(address.broadcast());
            } else if (X86RegisterModel.isMemory(operand)) {
                Optional<Operand> memory = memory(operand, "");
                if (memory.isEmpty()) {
                    return Optional.empty();
                }
                sources.add(memory.get());
                shape.append('_');
            } else if (X86Registers.canonical(operand) != null) {
                sources.add(new Register(X86Registers.canonical(operand)));
                shape.append('_');
            } else {
                operand.appendTo(shape);
            }
        }
        return Optional.of(new Compute(shape.toString(), sources));
    }

    // An integer operation on an element in memory: "add dword ptr [rcx + 4*rdi + 0x10], edx".
    private Optional<Operation> update(String mnemonic, List<instructive.disassemble.Operand> operands) {
        if (!UPDATES.contains(mnemonic)) {
            return Optional.empty();
        }
        Optional<Operand> to = memory(operands.get(0), "");
        if (to.isEmpty() || !(to.get() instanceof Memory memory)) {
            return Optional.empty();
        }
        List<Operand> sources = new ArrayList<>(List.of(memory));
        StringBuilder shape = new StringBuilder(mnemonic).append(' ').append(memory.shape()).append(" _");
        for (int i = 1; i < operands.size(); i++) {
            instructive.disassemble.Operand operand = operands.get(i);
            String register = X86Registers.canonical(operand);
            shape.append(", ");
            if (register != null) {
                sources.add(new Register(register));
                shape.append('_');
            } else {
                operand.appendTo(shape);
            }
        }
        return Optional.of(new Update(memory, new Compute(shape.toString(), sources)));
    }

    @Override
    public Optional<String> reduction(Instruction instruction) {
        String mnemonic = instruction.mnemonic();
        if (!REDUCTIONS.contains(mnemonic) || !instruction.isDecoded() || !instruction.hasOperandList()
                || instruction.operandCount() != 2) {
            return Optional.empty();
        }
        instructive.disassemble.Operand first = instruction.operand(0);
        instructive.disassemble.Operand second = instruction.operand(1);
        String register = X86Registers.canonical(first);
        if (register == null || isXmm(first) || first.equals(second)) {
            return Optional.empty();
        }
        String width = width((instructive.disassemble.Operand.Register) first);
        if (mnemonic.equals("imul") && width.equals("q")) {
            return Optional.empty();
        }
        boolean source = X86RegisterModel.isMemory(second)
                ? memory(second, "").filter(operand -> !(operand instanceof Constant)).isPresent()
                : X86Registers.canonical(second) != null && !isXmm(second)
                        && width((instructive.disassemble.Operand.Register) second).equals(width);
        return source ? Optional.of(mnemonic + " " + width) : Optional.empty();
    }

    @Override
    public boolean isVector(Instruction instruction) {
        if (!instruction.hasOperandList()) {
            return false;
        }
        if (X86Operands.isWide(instruction)) {
            return true;
        }
        if (instruction.kind() != InstructionKind.SIMD || !X86Operands.namesXmm(instruction)) {
            return false;
        }
        String mnemonic = instruction.mnemonic();
        boolean registersOnly = !X86Operands.hasMemory(instruction);
        if (REGISTER_MOVES.contains(mnemonic) && registersOnly) {
            return false;
        }
        if (!ZEROING.contains(mnemonic)) {
            return true;
        }
        // A zeroing idiom names one register throughout.
        for (int i = 1, count = instruction.operandCount(); i < count; i++) {
            if (!instruction.operand(i).equals(instruction.operand(0))) {
                return true;
            }
        }
        return instruction.operandCount() == 0;
    }

    // One element in memory, or a constant if it's addressed relative to the instruction
    // pointer; empty if it's addressed another way (a segment, masked, broadcast) or isn't
    // one element.
    private static Optional<Operand> memory(instructive.disassemble.Operand operand, String mnemonic) {
        Pointer pointer = X86Operands.plainPointer(operand);
        if (pointer == null) {
            return Optional.empty();
        }
        int size = pointer.size();
        if (size != 1 && size != 2 && size != 4 && size != 8) {
            return Optional.empty();
        }
        String sizeName = SIZE_NAMES[size];
        String shape = mnemonic.isEmpty() ? sizeName : mnemonic + " " + sizeName;
        if (pointer.base() == X86Registers.RIP) {
            return Optional.of(new Constant("constant " + shape + " " + pointer.address()));
        }
        // "r11 + 8*r14 + 0x10": the displacement, if written as a term of its own.
        boolean stack = pointer.base() != null && pointer.base().name().equals("rsp");
        boolean registers = pointer.base() != null || pointer.index() != null;
        long displacement = !registers && pointer.displacement() < 0 ? 0 : pointer.displacement();
        return Optional.of(stack ? new StackSlot(size, displacement) : new Memory(size, displacement, shape));
    }

    private static final String[] SIZE_NAMES = {null, "byte", "word", null, "dword", null, null, null, "qword"};

    private static boolean isXmm(instructive.disassemble.Operand operand) {
        return operand instanceof instructive.disassemble.Operand.Register register
                && register.bank() == X86Registers.XMM;
    }

    // A register's width, as a letter: q, d, w, b for general registers, x for xmm.
    private static String width(instructive.disassemble.Operand.Register register) {
        return switch (register.bank()) {
            case X86Registers.XMM -> "x";
            case X86Registers.GENERAL_64 -> "q";
            case X86Registers.GENERAL_32 -> "d";
            case X86Registers.GENERAL_8, X86Registers.HIGH_8 -> "b";
            default -> "w";
        };
    }
}
