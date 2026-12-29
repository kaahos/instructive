package instructive.analyse.aarch64;

import instructive.analyse.VectorisationModel;
import instructive.disassemble.Instruction;
import instructive.disassemble.InstructionKind;
import instructive.disassemble.aarch64.Aarch64Operands;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * {@link VectorisationModel} for AArch64, over {@link instructive.disassemble.aarch64.Aarch64Disassembler}'s
 * text and {@link instructive.disassemble.aarch64.Aarch64RegisterModel}'s register names.
 *
 * <p>Operations with an Advanced SIMD equivalent: floating-point arithmetic and
 * conversions, and integer add, subtract, logic, shifts and extensions on any width.
 * Multiplies only on 32-bit registers: Advanced SIMD has no 64-bit multiply. Loads and
 * stores are the single-register forms with an immediate offset, or none; addressed from
 * {@code sp}, they reload and spill registers. {@code ldp} of two registers with an
 * immediate offset is a {@link LoadPair}. Reductions are {@code add}, {@code and},
 * {@code orr}, {@code eor} and 32-bit {@code mul} of two registers of one width, with no
 * shift or extension. A loop is vectorised if it has an instruction the disassembler
 * classifies as SIMD, or loads or stores a whole vector register, a structure of them, or SVE
 * vectors and predicates.
 */
public final class Aarch64VectorisationModel implements VectorisationModel {

    private static final Set<String> VECTORISABLE = Set.of(
            "fadd", "fsub", "fmul", "fdiv", "fmadd", "fmsub", "fnmadd", "fnmsub", "fnmul", "fneg", "fabs",
            "fsqrt", "fmax", "fmin", "fmaxnm", "fminnm", "fcvt", "scvtf", "ucvtf", "fcvtzs", "fcvtzu",
            "frintn", "frintm", "frintp", "frintz", "frinta", "frinti", "frintx",
            "add", "sub", "neg", "and", "orr", "eor", "bic", "orn", "mvn", "lsl", "lsr", "asr",
            "sxtb", "sxth", "sxtw", "uxtb", "uxth");
    private static final Set<String> NARROW_ONLY = Set.of("mul", "madd", "msub", "mneg");
    private static final Set<String> MOVES = Set.of("mov", "fmov");
    private static final Set<String> LOADS = Set.of(
            "ldr", "ldur", "ldrb", "ldurb", "ldrh", "ldurh", "ldrsb", "ldursb", "ldrsh", "ldursh", "ldrsw", "ldursw");
    private static final Set<String> STORES = Set.of("str", "stur", "strb", "sturb", "strh", "sturh");
    private static final Set<String> REDUCTIONS = Set.of("add", "and", "orr", "eor");
    private static final Set<InstructionKind> LOAD_OR_STORE = Set.of(InstructionKind.LOAD, InstructionKind.STORE);

    @Override
    public Optional<Operation> describe(Instruction instruction) {
        String mnemonic = instruction.mnemonic();
        if (!instruction.hasOperandList()) {
            return Optional.empty();
        }
        if (mnemonic.equals("ldp")) {
            return loadPair(instruction);
        }
        if (LOADS.contains(mnemonic) || STORES.contains(mnemonic)) {
            instructive.disassemble.Operand.Memory address = address(instruction);
            int size = elementSize(instruction);
            List<instructive.disassemble.Operand.Register> registers = ScalarRegisters.of(instruction);
            if (address == null || size == 0 || size == 16 || registers.isEmpty()) {
                return Optional.empty();
            }
            long displacement = address.offset() == null ? 0 : Aarch64Operands.value(address.offset());
            instructive.disassemble.Operand.Register data = registers.get(0);
            boolean zero = data.name().endsWith("zr");
            if (Aarch64Operands.is(address.base(), "sp")) {
                StackSlot slot = new StackSlot(size, displacement);
                if (LOADS.contains(mnemonic)) {
                    return Optional.of(new Reload(slot));
                }
                return zero ? Optional.empty() : Optional.of(new Spill(data.canonical(), slot));
            }
            Memory memory = new Memory(size, displacement, mnemonic + " " + Aarch64Operands.firstChar(instruction));
            if (LOADS.contains(mnemonic)) {
                return Optional.of(new Load(memory));
            }
            return zero ? Optional.empty() : Optional.of(new Store(data.canonical(), memory));
        }
        List<instructive.disassemble.Operand.Register> registers = ScalarRegisters.of(instruction);
        if (MOVES.contains(mnemonic) && registers.size() == 2 && !ScalarRegisters.hasHash(instruction)
                && !registers.get(1).name().endsWith("zr")) {
            return Optional.of(new Move(registers.get(1).canonical()));
        }
        boolean vectorisable = VECTORISABLE.contains(mnemonic)
                || (NARROW_ONLY.contains(mnemonic) && Aarch64Operands.firstChar(instruction) == 'w');
        if (!vectorisable || registers.isEmpty() || registers.get(0).name().equals("sp")) {
            return Optional.empty();
        }
        // The text with the destination replaced by its width and each source by "_".
        List<String> names = new ArrayList<>();
        String shape = ScalarRegisters.shape(instruction, names);
        if (shape == null) {
            return Optional.empty();
        }
        List<Operand> sources = new ArrayList<>(names.size());
        for (String name : names) {
            sources.add(new Register(name));
        }
        return Optional.of(new Compute(shape, sources));
    }

    // The memory operand ending the instruction, with an integer offset or none:
    // "[x11, #0x28]", "[x11]", "[sp, #0x8]"; null if there is none.
    private static instructive.disassemble.Operand.Memory address(Instruction instruction) {
        int count = instruction.operandCount();
        if (count == 0 || !(instruction.operand(count - 1) instanceof instructive.disassemble.Operand.Memory memory)
                || !(Aarch64Operands.isGeneral(memory.base()) || Aarch64Operands.is(memory.base(), "sp"))
                || memory.extend() != null || memory.preIndexed()
                || memory.offset() != null && !Aarch64Operands.isInteger(memory.offset())) {
            return null;
        }
        return memory;
    }

    // Two adjacent elements loaded by "ldp w12, w11, [x1, #0x10]", two registers of one kind
    // with an immediate offset and no writeback: each as a single "ldr" of its register would
    // load it.
    private static Optional<Operation> loadPair(Instruction instruction) {
        if (instruction.operandCount() != 3
                || !(instruction.operand(0) instanceof instructive.disassemble.Operand.Register first)
                || !(instruction.operand(1) instanceof instructive.disassemble.Operand.Register second)
                || !(instruction.operand(2) instanceof instructive.disassemble.Operand.Memory address)
                || first.bank() != second.bank() || "wxsd".indexOf(first.bank()) < 0 || !numbered(first)
                || !numbered(second) || !Aarch64Operands.isGeneral(address.base()) || address.extend() != null
                || address.preIndexed() || address.offset() != null && !Aarch64Operands.isInteger(address.offset())) {
            return Optional.empty();
        }
        char kind = first.bank();
        int size = kind == 'w' || kind == 's' ? 4 : 8;
        long displacement = address.offset() == null ? 0 : Aarch64Operands.value(address.offset());
        String shape = "ldr " + kind;
        return Optional.of(new LoadPair(first.canonical(), new Memory(size, displacement, shape), second.canonical(),
                new Memory(size, displacement + size, shape)));
    }

    // A register written as its bank's letter and a number: not a zero register or sp.
    private static boolean numbered(instructive.disassemble.Operand.Register register) {
        return register.suffix().isEmpty() && register.canonical() != null && !register.name().endsWith("sp");
    }

    @Override
    public Optional<String> reduction(Instruction instruction) {
        String mnemonic = instruction.mnemonic();
        if (!instruction.hasOperandList()) {
            return Optional.empty();
        }
        boolean associative = REDUCTIONS.contains(mnemonic)
                || (mnemonic.equals("mul") && Aarch64Operands.firstChar(instruction) == 'w');
        // "add w13, w0, w12": two registers combined into a third, all of one width.
        if (!associative || instruction.operandCount() != 3) {
            return Optional.empty();
        }
        char width = 0;
        for (int i = 0; i < 3; i++) {
            instructive.disassemble.Operand operand = instruction.operand(i);
            if (!Aarch64Operands.isGeneral(operand)) {
                return Optional.empty();
            }
            char bank = ((instructive.disassemble.Operand.Register) operand).bank();
            if (i > 0 && bank != width) {
                return Optional.empty();
            }
            width = bank;
        }
        return Optional.of(mnemonic + " " + width);
    }

    @Override
    public boolean isVector(Instruction instruction) {
        // Vector arithmetic, and loads and stores of whole vector registers ("ldr q16",
        // SVE's "ldr z16" and predicates), structures of them ("ld1 { v0.4s, v1.4s }") and
        // SVE's vectors ("ld1w { z16.s }").
        if (instruction.kind() == InstructionKind.SIMD) {
            return true;
        }
        if (!LOAD_OR_STORE.contains(instruction.kind()) || !instruction.hasOperandList()) {
            return false;
        }
        char first = Aarch64Operands.firstChar(instruction);
        if (first == 'q' || first == 'v' || first == 'z' || first == 'p') {
            return true;
        }
        if (instruction.operand(0) instanceof instructive.disassemble.Operand.RegisterList list) {
            char bank = list.registers()[0].bank();
            return bank == 'v' || bank == 'z';
        }
        return false;
    }

    // The size of the element a single-register load or store moves, or 0 if unknown.
    private static int elementSize(Instruction instruction) {
        String mnemonic = instruction.mnemonic();
        if (mnemonic.endsWith("sw")) {
            return 4;
        }
        if (mnemonic.endsWith("b")) {
            return 1;
        }
        if (mnemonic.endsWith("h")) {
            return 2;
        }
        return switch (Aarch64Operands.firstChar(instruction)) {
            case 'b' -> 1;
            case 'h' -> 2;
            case 'w', 's' -> 4;
            case 'x', 'd' -> 8;
            case 'q' -> 16;
            default -> 0;
        };
    }
}
