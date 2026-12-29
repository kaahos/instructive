package instructive.analyse.aarch64;

import static instructive.disassemble.aarch64.Aarch64Operands.is;
import static instructive.disassemble.aarch64.Aarch64Operands.isGeneral;

import instructive.analyse.CheckModel;
import instructive.disassemble.Instruction;
import instructive.disassemble.InstructionKind;
import instructive.disassemble.Operand.Immediate;
import instructive.disassemble.Operand.Memory;
import instructive.disassemble.Operand.Register;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;

/**
 * {@link CheckModel} for AArch64, over {@link instructive.disassemble.aarch64.Aarch64Disassembler}'s
 * text. C2's checks and failure paths:
 * <pre>
 * cbz w13, throw              // null check
 * cmp w12, w15                // range check: index against length
 * b.hs throw
 * ...
 * throw:
 * ldp x29, x30, [sp, #0x10]   // pop the frame
 * add sp, sp, #0x20
 * b StubRoutines::forward_exception
 * trap:
 * mov w1, #-0x1c              // the trap's request
 * bl uncommon_trap
 * </pre>
 * A compressed oop is decoded with {@code lsl}, {@code add} (of the heap base) or
 * {@code mov}.
 */
public final class Aarch64CheckModel implements CheckModel {

    private static final Set<String> UNSIGNED = Set.of("b.hs", "b.hi", "b.ls", "b.lo");
    private static final Set<String> DERIVING = Set.of("lsl", "add", "mov");

    @Override
    public OptionalInt zeroTest(List<Instruction> code, int branch) {
        String mnemonic = code.get(branch).mnemonic();
        return mnemonic.equals("cbz") || mnemonic.equals("cbnz") ? OptionalInt.of(branch) : OptionalInt.empty();
    }

    @Override
    public Optional<List<String>> unsignedCompare(List<Instruction> code, int branch) {
        if (branch == 0 || !UNSIGNED.contains(code.get(branch).mnemonic())) {
            return Optional.empty();
        }
        // "cmp w1, w2"
        Instruction compare = code.get(branch - 1);
        if (!compare.mnemonic().equals("cmp") || !compare.hasOperandList() || compare.operandCount() != 2
                || !isGeneral(compare.operand(0)) || !isGeneral(compare.operand(1))) {
            return Optional.empty();
        }
        return Optional.of(List.of(((Register) compare.operand(0)).canonical(), ((Register) compare.operand(1)).canonical()));
    }

    @Override
    public OptionalInt trapRequest(Instruction instruction) {
        // "mov w1, #-0x1c"
        if (!instruction.mnemonic().equals("mov") || !instruction.hasOperandList() || instruction.operandCount() != 2
                || !is(instruction.operand(0), "w1") || !(instruction.operand(1) instanceof Immediate request)
                || !request.isInteger() || request.format() == Immediate.HEX || request.value() >= 0) {
            return OptionalInt.empty();
        }
        return OptionalInt.of((int) request.value());
    }

    @Override
    public boolean popsFrame(Instruction instruction) {
        // "ldp x29, x30, [sp, #0x10]"
        return instruction.mnemonic().equals("ldp") && instruction.hasOperandList() && instruction.operandCount() >= 3
                && is(instruction.operand(0), "x29") && is(instruction.operand(1), "x30")
                && instruction.operand(2) instanceof Memory memory && is(memory.base(), "sp");
    }

    @Override
    public Set<String> dereferences(Instruction instruction) {
        if (instruction.kind() != InstructionKind.LOAD && instruction.kind() != InstructionKind.STORE
                || !instruction.hasOperandList()) {
            return Set.of();
        }
        // The first memory operand based on a general register.
        for (int i = 0, count = instruction.operandCount(); i < count; i++) {
            if (instruction.operand(i) instanceof Memory memory && isGeneral(memory.base())) {
                return Set.of(memory.base().canonical());
            }
        }
        return Set.of();
    }

    @Override
    public boolean derivesAddress(Instruction instruction) {
        return DERIVING.contains(instruction.mnemonic());
    }
}
