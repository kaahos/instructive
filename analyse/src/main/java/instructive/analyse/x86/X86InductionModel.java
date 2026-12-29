package instructive.analyse.x86;

import instructive.analyse.InductionModel;
import instructive.disassemble.Instruction;
import instructive.disassemble.InstructionKind;
import instructive.disassemble.x86.X86Registers;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;

/**
 * {@link InductionModel} for x86-64, over {@link instructive.disassemble.x86.X86Disassembler}'s
 * Intel syntax. A loop steps its index with {@code inc ecx} or {@code add ecx, 0x10}
 * ({@code lea ecx, [rcx + 0x10]} too), and reaches elements through the index of a
 * memory operand ({@code add eax, dword ptr [rsi + 4*rcx + 0x10]}, loads often folded
 * into other instructions), an index sign-extended first ({@code movsxd r10, ecx}), or a
 * base register, the element's size given by the operand's {@code ptr} keyword.
 */
public final class X86InductionModel implements InductionModel {

    @Override
    public Optional<Step> step(Instruction instruction) {
        if (!instruction.hasOperandList() || instruction.operandCount() == 0
                || !X86Address.isGeneralRegister(instruction.operand(0))) {
            return Optional.empty();
        }
        int count = instruction.operandCount();
        boolean wide = X86Registers.isWide(instruction.operand(0));
        switch (instruction.mnemonic()) {
            case "inc", "dec" -> {
                return count == 1
                        ? Optional.of(new Step(instruction.mnemonic().equals("inc") ? 1 : -1, wide)) : Optional.empty();
            }
            case "add", "sub" -> {
                if (count != 2 || !X86Operands.isImmediate(instruction.operand(1))) {
                    return Optional.empty();
                }
                long amount = X86Operands.value(instruction.operand(1));
                return Optional.of(new Step(instruction.mnemonic().equals("add") ? amount : -amount, wide));
            }
            case "lea" -> {
                // lea ecx, [rcx + 0x10]: a base and a displacement, no index.
                Optional<X86Address> address = count == 2 ? X86Address.of(instruction.operand(1)) : Optional.empty();
                return address.filter(a -> a.base() != null && a.index() == null && a.displacement() != 0)
                        .map(a -> new Step(a.displacement(), wide));
            }
            default -> {
                return Optional.empty();
            }
        }
    }

    @Override
    public boolean isMove(Instruction instruction) {
        return instruction.mnemonic().equals("mov") && instruction.hasOperandList() && instruction.operandCount() == 2
                && X86Address.isGeneralRegister(instruction.operand(0)) && X86Address.isGeneralRegister(instruction.operand(1));
    }

    @Override
    public Set<String> indexes(Instruction instruction) {
        Set<String> indexes = new HashSet<>();
        if (!instruction.hasOperandList()) {
            return indexes;
        }
        int count = instruction.operandCount();
        if (instruction.mnemonic().equals("movsxd") && count == 2 && X86Address.isGeneralRegister(instruction.operand(1))) {
            indexes.add(X86Registers.canonical(instruction.operand(1)));
        }
        for (int i = 0; i < count; i++) {
            X86Address.of(instruction.operand(i)).map(X86Address::index).ifPresent(indexes::add);
        }
        return indexes;
    }

    @Override
    public Optional<Access> access(Instruction instruction) {
        if (instruction.mnemonic().equals("lea") || instruction.mnemonic().equals("nop")
                || instruction.kind() == InstructionKind.PREFETCH || !instruction.hasOperandList()) {
            return Optional.empty();
        }
        for (int i = 0, count = instruction.operandCount(); i < count; i++) {
            Optional<X86Address> address = X86Address.of(instruction.operand(i));
            if (address.isPresent() && address.get().base() != null && address.get().size() > 0) {
                return Optional.of(new Access(address.get().base(), address.get().size()));
            }
        }
        return Optional.empty();
    }
}
