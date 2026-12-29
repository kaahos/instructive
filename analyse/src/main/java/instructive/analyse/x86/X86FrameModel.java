package instructive.analyse.x86;

import instructive.analyse.FrameModel;
import instructive.disassemble.Instruction;
import instructive.disassemble.Operand.Pointer;
import instructive.disassemble.Operand.Register;
import instructive.disassemble.x86.X86RegisterModel;
import java.util.Optional;
import java.util.Set;

/** {@link FrameModel} for x86-64: HotSpot keeps the current thread in {@code r15}. */
public final class X86FrameModel implements FrameModel {
    @Override
    public String stackPointer() {
        return "rsp";
    }

    @Override
    public String threadRegister() {
        return "r15";
    }

    @Override
    public Set<String> callRegisters() {
        return Set.of("rdi", "rsi", "rdx", "rcx", "r8", "r9", "rax", "r10");
    }

    @Override
    public boolean isSafepointPoll(Instruction instruction) {
        // "test dword ptr [r10], eax"
        if (!instruction.mnemonic().equals("test") || !instruction.hasOperandList() || instruction.operandCount() != 2) {
            return false;
        }
        Pointer poll = X86Operands.plainPointer(instruction.operand(0));
        return poll != null && poll.size() == 4 && poll.base() != null && poll.base().name().startsWith("r")
                && poll.index() == null && poll.displacement() == 0 && X86Operands.is(instruction.operand(1), "eax");
    }

    // The first operand of byte to zmmword size at rsp plus an immediate.
    @Override
    public Optional<StackSlot> stackSlot(Instruction instruction) {
        if (!instruction.hasOperandList()) {
            return Optional.empty();
        }
        for (int i = 0, count = instruction.operandCount(); i < count; i++) {
            Pointer slot = X86RegisterModel.pointer(instruction.operand(i));
            if (slot == null || slot.segment() != null || slot.base() == null || !slot.base().name().equals("rsp")
                    || slot.index() != null) {
                continue;
            }
            int length = switch (slot.size()) {
                case 1, 2, 4, 8, 16, 32, 64 -> slot.size();
                default -> 0;
            };
            if (length > 0) {
                return Optional.of(new StackSlot(slot.displacement(), length));
            }
        }
        return Optional.empty();
    }

    @Override
    public boolean loadsPollingWord(Instruction instruction) {
        // "mov r10, qword ptr [r15 + 0x28]"
        return instruction.mnemonic().equals("mov") && instruction.hasOperandList() && instruction.operandCount() == 2
                && instruction.operand(0) instanceof Register register && register.name().startsWith("r")
                && X86Operands.threadField(instruction.operand(1)) > 0;
    }
}
