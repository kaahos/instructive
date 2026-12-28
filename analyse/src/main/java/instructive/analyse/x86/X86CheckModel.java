package instructive.analyse.x86;

import instructive.analyse.CheckModel;
import instructive.disassemble.Instruction;
import instructive.disassemble.InstructionKind;
import instructive.disassemble.x86.X86RegisterModel;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.OptionalInt;
import java.util.Set;

/**
 * {@link CheckModel} for x86-64, over {@link instructive.disassemble.x86.X86Disassembler}'s
 * Intel syntax. C2's checks and failure paths:
 * <pre>
 * test edx, edx                  // null check
 * je throw
 * cmp ebx, r8d                   // range check: index against length
 * jae throw
 * ...
 * throw:
 * movabs rsi, 0xe2600000         // the preallocated exception
 * add rsp, 0x20
 * pop rbp                        // pop the frame
 * jmp StubRoutines::forward_exception
 * trap:
 * mov esi, 0xffffffe4            // the trap's request, -0x1c
 * call uncommon_trap
 * </pre>
 * An empty array is tested with {@code test r8d, r8d} then {@code jbe}. A compressed oop
 * is decoded with {@code shl} by 3, {@code lea}, {@code add} (of the heap base,
 * {@code r12}) or {@code mov}, or in the operand that uses it
 * ({@code [r12 + 8*r11 + 0xc]}, or {@code [8*r11 + 0xc]} when the heap's base is 0).
 */
public final class X86CheckModel implements CheckModel {
    private static final Pattern REQUEST = Pattern.compile("0x[0-9a-f]{1,8}");

    // One matcher per pattern, reset for each instruction rather than built for it: a
    // Matcher allocates its group and local arrays. An instance isn't thread-safe, then;
    // each Analysis has its own.
    private final Matcher requestMatcher = REQUEST.matcher("");

    private static final Set<String> ZERO_BRANCHES = Set.of("je", "jne", "jbe", "ja");
    private static final Set<String> UNSIGNED = Set.of("jae", "ja", "jbe", "jb");
    private static final Set<String> DERIVING = Set.of("mov", "shl", "add", "lea");
    private static final String HEAP_BASE = "r12";

    @Override
    public OptionalInt zeroTest(List<Instruction> code, int branch) {
        if (branch == 0 || !ZERO_BRANCHES.contains(code.get(branch).mnemonic())) {
            return OptionalInt.empty();
        }
        Instruction test = code.get(branch - 1);
        List<String> operands = X86RegisterModel.split(test.operands());
        if (!test.mnemonic().equals("test") || operands.size() != 2 || !operands.get(0).equals(operands.get(1))
                || !X86Address.isGeneralRegister(operands.get(0))) {
            return OptionalInt.empty();
        }
        return OptionalInt.of(branch - 1);
    }

    @Override
    public Optional<List<String>> unsignedCompare(List<Instruction> code, int branch) {
        if (branch == 0 || !UNSIGNED.contains(code.get(branch).mnemonic())) {
            return Optional.empty();
        }
        Instruction compare = code.get(branch - 1);
        List<String> operands = X86RegisterModel.split(compare.operands());
        if (!compare.mnemonic().equals("cmp") || operands.size() != 2 || !X86Address.isGeneralRegister(operands.get(0)) || !X86Address.isGeneralRegister(operands.get(1))) {
            return Optional.empty();
        }
        return Optional.of(List.of(X86RegisterModel.canonical(operands.get(0)), X86RegisterModel.canonical(operands.get(1))));
    }

    @Override
    public OptionalInt trapRequest(Instruction instruction) {
        List<String> operands = X86RegisterModel.split(instruction.operands());
        if (!instruction.mnemonic().equals("mov") || operands.size() != 2 || !operands.get(0).equals("esi")
                || !requestMatcher.reset(operands.get(1)).matches()) {
            return OptionalInt.empty();
        }
        int request = (int) Long.parseLong(operands.get(1).substring(2), 16);
        return request < 0 ? OptionalInt.of(request) : OptionalInt.empty();
    }

    @Override
    public boolean popsFrame(Instruction instruction) {
        return instruction.mnemonic().equals("pop") && instruction.operands().equals("rbp");
    }

    @Override
    public Set<String> dereferences(Instruction instruction) {
        if (instruction.mnemonic().equals("lea") || instruction.mnemonic().equals("nop")
                || instruction.kind() == InstructionKind.PREFETCH) {
            return Set.of();
        }
        Set<String> registers = new HashSet<>();
        for (String operand : X86RegisterModel.split(instruction.operands())) {
            X86Address.parse(operand).ifPresent(address -> {
                if (address.base() != null && !address.base().equals(HEAP_BASE)) {
                    registers.add(address.base());
                }
                if (address.index() != null && address.scale() == 8
                        && (address.base() == null || address.base().equals(HEAP_BASE))) {
                    registers.add(address.index());
                }
            });
        }
        return registers;
    }

    @Override
    public boolean derivesAddress(Instruction instruction) {
        if (!DERIVING.contains(instruction.mnemonic())) {
            return false;
        }
        // A computation on registers, not a load of a value from memory.
        return instruction.mnemonic().equals("lea")
                || X86RegisterModel.split(instruction.operands()).stream().noneMatch(X86RegisterModel::isMemory);
    }
}
