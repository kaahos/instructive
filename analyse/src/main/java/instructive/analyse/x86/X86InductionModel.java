package instructive.analyse.x86;

import instructive.analyse.InductionModel;
import instructive.disassemble.Instruction;
import instructive.disassemble.InstructionKind;
import instructive.disassemble.x86.X86RegisterModel;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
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
    private static final Pattern IMMEDIATE = Pattern.compile("-?(?:0x[0-9a-f]+|\\d+)");

    // One matcher per pattern, reset for each instruction rather than built for it: a
    // Matcher allocates its group and local arrays. An instance isn't thread-safe, then;
    // each Analysis has its own.
    private final Matcher immediateMatcher = IMMEDIATE.matcher("");

    @Override
    public Optional<Step> step(Instruction instruction) {
        List<String> operands = X86RegisterModel.split(instruction.operands());
        if (operands.isEmpty() || !X86Address.isGeneralRegister(operands.get(0))) {
            return Optional.empty();
        }
        String destination = operands.get(0);
        boolean wide = X86RegisterModel.canonical(destination).equals(destination);
        switch (instruction.mnemonic()) {
            case "inc", "dec" -> {
                return operands.size() == 1
                        ? Optional.of(new Step(instruction.mnemonic().equals("inc") ? 1 : -1, wide)) : Optional.empty();
            }
            case "add", "sub" -> {
                if (operands.size() != 2 || !immediate(operands.get(1))) {
                    return Optional.empty();
                }
                long amount = Long.decode(operands.get(1));
                return Optional.of(new Step(instruction.mnemonic().equals("add") ? amount : -amount, wide));
            }
            case "lea" -> {
                // lea ecx, [rcx + 0x10]: a base and a displacement, no index.
                Optional<X86Address> address = operands.size() == 2 ? X86Address.parse(operands.get(1)) : Optional.empty();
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
        List<String> operands = X86RegisterModel.split(instruction.operands());
        return instruction.mnemonic().equals("mov") && operands.size() == 2 && X86Address.isGeneralRegister(operands.get(0)) && X86Address.isGeneralRegister(operands.get(1));
    }

    @Override
    public Set<String> indexes(Instruction instruction) {
        Set<String> indexes = new HashSet<>();
        List<String> operands = X86RegisterModel.split(instruction.operands());
        if (instruction.mnemonic().equals("movsxd") && operands.size() == 2 && X86Address.isGeneralRegister(operands.get(1))) {
            indexes.add(X86RegisterModel.canonical(operands.get(1)));
        }
        for (String operand : operands) {
            X86Address.parse(operand).map(X86Address::index).ifPresent(indexes::add);
        }
        return indexes;
    }

    @Override
    public Optional<Access> access(Instruction instruction) {
        if (instruction.mnemonic().equals("lea") || instruction.mnemonic().equals("nop")
                || instruction.kind() == InstructionKind.PREFETCH) {
            return Optional.empty();
        }
        for (String operand : X86RegisterModel.split(instruction.operands())) {
            Optional<X86Address> address = X86Address.parse(operand);
            if (address.isPresent() && address.get().base() != null && address.get().size() > 0) {
                return Optional.of(new Access(address.get().base(), address.get().size()));
            }
        }
        return Optional.empty();
    }

    private boolean immediate(String operand) {
        return immediateMatcher.reset(operand).matches();
    }
}
