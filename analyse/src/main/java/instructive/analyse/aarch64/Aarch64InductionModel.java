package instructive.analyse.aarch64;

import instructive.analyse.InductionModel;
import instructive.disassemble.Instruction;
import instructive.disassemble.InstructionKind;
import instructive.disassemble.Operand;
import instructive.disassemble.Operand.Immediate;
import instructive.disassemble.Operand.Memory;
import instructive.disassemble.Operand.Register;
import instructive.disassemble.Operand.Shift;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;

import static instructive.disassemble.aarch64.Aarch64Operands.firstChar;
import static instructive.disassemble.aarch64.Aarch64Operands.is;
import static instructive.disassemble.aarch64.Aarch64Operands.isGeneral;
import static instructive.disassemble.aarch64.Aarch64Operands.isInteger;
import static instructive.disassemble.aarch64.Aarch64Operands.value;

/**
 * {@link InductionModel} for AArch64, over the operands {@link instructive.disassemble.aarch64.Aarch64Disassembler}
 * decodes. A loop steps its index with {@code add w1, w1, #0x1}, or a pointer by an
 * element's size, and reaches elements through an extended or shifted index
 * ({@code add x10, x11, w13, sxtw #2}, {@code [x1, x2, lsl #2]}), an index scaled by an
 * instruction of its own ({@code sbfiz x10, x29, #2, #32}, which C2 emits when several
 * arrays share an index), or a base register.
 */
public final class Aarch64InductionModel implements InductionModel {

    // An instruction scaling or extending its source on its own, as an index:
    // "sbfiz x10, x29, #2, #32", "lsl x1, x2, #3", "sxtw x1, w2".
    private static final Set<String> SCALING = Set.of("sbfiz", "ubfiz", "lsl", "sxtw", "uxtw");
    // What an index register is extended or shifted by: "w13, sxtw #2", "x2, lsl #2".
    private static final Set<String> INDEX_EXTENDS = Set.of("sxtw", "uxtw", "sxtx", "uxtx", "lsl");

    @Override
    public Optional<Step> step(Instruction instruction) {
        String mnemonic = instruction.mnemonic();
        if (!(mnemonic.equals("add") || mnemonic.equals("sub")) || !instruction.hasOperandList()) {
            return Optional.empty();
        }
        // "add w1, w1, #0x1", "add x1, x1, #0x1, lsl #12"
        int count = instruction.operandCount();
        if (!(count == 3 || count == 4 && isLsl12(instruction.operand(3))) || !isGeneral(instruction.operand(0))
                || !isGeneral(instruction.operand(1)) || !isInteger(instruction.operand(2))) {
            return Optional.empty();
        }
        long amount = value(instruction.operand(2));
        if (count == 4) {
            amount <<= 12;
        }
        boolean wide = ((Register) instruction.operand(0)).bank() == 'x';
        return Optional.of(new Step(mnemonic.equals("add") ? amount : -amount, wide));
    }

    private static boolean isLsl12(Operand operand) {
        return operand instanceof Shift shift && shift.operation().equals("lsl") && shift.amount() != null
                && shift.amount().value() == 12;
    }

    @Override
    public boolean isMove(Instruction instruction) {
        return instruction.mnemonic().equals("mov") && instruction.hasOperandList() && instruction.operandCount() == 2
                && isGeneral(instruction.operand(0)) && isGeneral(instruction.operand(1));
    }

    @Override
    public Set<String> indexes(Instruction instruction) {
        Set<String> indexes = new HashSet<>();
        if (!instruction.hasOperandList()) {
            return indexes;
        }
        int count = instruction.operandCount();
        if (SCALING.contains(instruction.mnemonic()) && count >= 2 && isGeneral(instruction.operand(0))
                && isGeneral(instruction.operand(1))) {
            boolean immediates = true;
            for (int i = 2; i < count && immediates; i++) {
                immediates = instruction.operand(i) instanceof Immediate immediate
                        && immediate.format() == Immediate.DECIMAL && immediate.value() >= 0;
            }
            if (immediates) {
                indexes.add(((Register) instruction.operand(1)).canonical());
            }
        }
        // A register extended or shifted, as an operand or a memory operand's index.
        for (int i = 0; i < count; i++) {
            Operand operand = instruction.operand(i);
            if (i + 1 < count && isGeneral(operand) && isIndexExtend(instruction.operand(i + 1))) {
                indexes.add(((Register) operand).canonical());
            } else if (operand instanceof Memory memory && isGeneral(memory.offset()) && isIndexExtend(memory.extend())) {
                indexes.add(((Register) memory.offset()).canonical());
            }
        }
        return indexes;
    }

    private static boolean isIndexExtend(Operand operand) {
        return operand instanceof Shift shift && INDEX_EXTENDS.contains(shift.operation());
    }

    @Override
    public Optional<Access> access(Instruction instruction) {
        if (instruction.kind() != InstructionKind.LOAD && instruction.kind() != InstructionKind.STORE
                || !instruction.hasOperandList()) {
            return Optional.empty();
        }
        int size = elementSize(instruction);
        if (size == 0) {
            return Optional.empty();
        }
        // The first memory operand based on a general register or sp.
        for (int i = 0, count = instruction.operandCount(); i < count; i++) {
            if (instruction.operand(i) instanceof Memory memory
                    && (isGeneral(memory.base()) || is(memory.base(), "sp"))) {
                return Optional.of(new Access(memory.base().canonical(), size));
            }
        }
        return Optional.empty();
    }

    // The size of one element a load or store moves (one register of a pair), or 0 if
    // unknown.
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
        return switch (firstChar(instruction)) {
            case 'b' -> 1;
            case 'h' -> 2;
            case 'w', 's' -> 4;
            case 'x', 'd' -> 8;
            case 'q' -> 16;
            default -> 0;
        };
    }
}
