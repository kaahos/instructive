package instructive.analyse.x86;

import instructive.analyse.AllocationModel;
import instructive.disassemble.Instruction;
import instructive.disassemble.Operand.Pointer;
import instructive.disassemble.Operand;
import instructive.disassemble.x86.X86Registers;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * {@link AllocationModel} for x86-64, over {@link instructive.disassemble.x86.X86Disassembler}'s
 * Intel syntax. HotSpot keeps the current thread in {@code r15}. C2's TLAB allocation is:
 * <pre>
 * mov rax, qword ptr [r15 + 0x1c8]     // the TLAB's top
 * mov r10, rax
 * add r10, 0x10                        // plus the object's size (lea r10, [rax + 0x10] is also accepted)
 * cmp r10, qword ptr [r15 + 0x1d8]     // its end
 * jae slow
 * mov qword ptr [r15 + 0x1c8], r10     // the new top
 * </pre>
 * with the offsets varying by JDK. Only 64-bit registers carry pointers, so only their
 * moves, adds and compares count.
 */
public final class X86AllocationModel implements AllocationModel {

    @Override
    public Optional<Operation> describe(Instruction instruction) {
        String mnemonic = instruction.mnemonic();
        if (!instruction.hasOperandList() || instruction.operandCount() != 2) {
            return Optional.empty();
        }
        Operand first = instruction.operand(0);
        Operand second = instruction.operand(1);
        switch (mnemonic) {
            case "mov" -> {
                long store = X86Operands.threadField(first);
                if (store >= 0 && X86Operands.isWide(second)) {
                    return Optional.of(new ThreadStore(store, X86Registers.canonical(second)));
                }
                long load = X86Operands.threadField(second);
                if (load >= 0 && X86Operands.isWide(first)) {
                    return Optional.of(new ThreadLoad(load));
                }
                return X86Operands.isWide(first) && X86Operands.isWide(second)
                        ? Optional.of(new Move(X86Registers.canonical(second))) : Optional.empty();
            }
            case "add" -> {
                if (!X86Operands.isWide(first)) {
                    return Optional.empty();
                }
                String destination = X86Registers.canonical(first);
                if (X86Operands.isUnsignedImmediate(second)) {
                    return Optional.of(new Bump(List.of(destination), OptionalLong.of(X86Operands.value(second))));
                }
                return X86Operands.isWide(second)
                        ? Optional.of(new Bump(List.of(destination, X86Registers.canonical(second)), OptionalLong.empty()))
                        : Optional.empty();
            }
            case "lea" -> {
                // "[rax + 0x10]", "[rax + rbx + 0x10]", "[rax + 8*rbx + 0x10]"
                Pointer address = X86Operands.plainPointer(second);
                if (!X86Operands.isWide(first) || address == null || address.size() != 0 || address.base() == null
                        || address.base().canonical() == null || address.displacement() < 0) {
                    return Optional.empty();
                }
                List<String> sources = new ArrayList<>();
                sources.add(address.base().canonical());
                if (address.index() != null) {
                    // An index register: a size computed at run time.
                    String index = address.index().canonical();
                    if (index == null) {
                        return Optional.empty();
                    }
                    sources.add(index);
                    return Optional.of(new Bump(sources, OptionalLong.empty()));
                }
                return Optional.of(new Bump(sources, OptionalLong.of(address.displacement())));
            }
            case "cmp" -> {
                if (!X86Operands.isWide(first)) {
                    return Optional.empty();
                }
                long field = X86Operands.threadField(second);
                if (field >= 0) {
                    return Optional.of(new Compare(List.of(X86Registers.canonical(first)), OptionalLong.of(field)));
                }
                return X86Operands.isWide(second)
                        ? Optional.of(new Compare(List.of(X86Registers.canonical(first), X86Registers.canonical(second)),
                                OptionalLong.empty()))
                        : Optional.empty();
            }
            default -> {
                return Optional.empty();
            }
        }
    }
}
