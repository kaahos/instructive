package instructive.analyse.x86;

import instructive.disassemble.Instruction;
import instructive.disassemble.Operand.Immediate;
import instructive.disassemble.Operand.Masked;
import instructive.disassemble.Operand.Pointer;
import instructive.disassemble.Operand.Register;
import instructive.disassemble.Operand.Word;
import instructive.disassemble.Operand;
import instructive.disassemble.x86.X86RegisterModel;
import instructive.disassemble.x86.X86Registers;

/** What the x86 models ask of operands, shared. */
final class X86Operands {
    private X86Operands() {
    }

    /** A 64-bit general register other than {@code rsp} and the thread register {@code r15}. */
    static boolean isWide(Operand operand) {
        return X86Registers.isWide(operand) && ((Register) operand).number() != 4 && ((Register) operand).number() != 15;
    }

    /** A 64-bit general register named {@code name}. */
    static boolean is(Operand operand, String name) {
        return operand instanceof Register register && register.name().equals(name);
    }

    /** An integer immediate written without a sign: {@code 0x10}. */
    static boolean isUnsignedImmediate(Operand operand) {
        return operand instanceof Immediate immediate && immediate.isUnsignedInteger();
    }

    /** An integer immediate: {@code 0x10}, {@code -0x8}. */
    static boolean isImmediate(Operand operand) {
        return operand instanceof Immediate immediate && immediate.isInteger();
    }

    static long value(Operand immediate) {
        return ((Immediate) immediate).value();
    }

    /** A plain memory operand: not masked or broadcast, with no segment; else null. */
    static Pointer plainPointer(Operand operand) {
        return operand instanceof Pointer pointer && pointer.segment() == null && pointer.broadcast().isEmpty()
                ? pointer : null;
    }

    /**
     * The offset of a thread field, {@code qword ptr [r15 + 0x1c8]}, {@code qword ptr [r15]};
     * -1 if the operand isn't one.
     */
    static long threadField(Operand operand) {
        Pointer pointer = plainPointer(operand);
        if (pointer == null || pointer.size() != 8 || pointer.index() != null || pointer.base() == null
                || !pointer.base().name().equals("r15") || pointer.displacement() < 0) {
            return -1;
        }
        return pointer.displacement();
    }

    /** {@code lock add dword ptr [rsp - 0x40], 0x0}'s operands: HotSpot's StoreLoad fence. */
    static boolean isStackFence(Instruction instruction) {
        if (instruction.operandCount() != 2) {
            return false;
        }
        Pointer pointer = plainPointer(instruction.operand(0));
        return pointer != null && pointer.size() > 0 && pointer.base() != null && pointer.base().name().equals("rsp")
                && pointer.index() == null && instruction.operand(1) instanceof Immediate zero
                && zero.isUnsignedInteger() && zero.value() == 0;
    }

    /** Whether any operand is a memory operand, masked or not. */
    static boolean hasMemory(Instruction instruction) {
        for (int i = 0, count = instruction.operandCount(); i < count; i++) {
            if (X86RegisterModel.isMemory(instruction.operand(i))) {
                return true;
            }
        }
        return false;
    }

    /** Whether the text has a brace: a mask, a broadcast, embedded rounding. */
    static boolean hasBrace(Instruction instruction) {
        for (int i = 0, count = instruction.operandCount(); i < count; i++) {
            Operand operand = instruction.operand(i);
            if (operand instanceof Masked || operand instanceof Pointer pointer && !pointer.broadcast().isEmpty()
                    || operand instanceof Word word && word.text().indexOf('{') >= 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether the instruction names a ymm or zmm register, or accesses a whole vector in
     * memory ({@code xmmword ptr}...).
     */
    static boolean isWide(Instruction instruction) {
        for (int i = 0, count = instruction.operandCount(); i < count; i++) {
            if (wide(instruction.operand(i))) {
                return true;
            }
        }
        return false;
    }

    private static boolean wide(Operand operand) {
        if (operand instanceof Register register) {
            return register.bank() == X86Registers.YMM || register.bank() == X86Registers.ZMM;
        }
        if (operand instanceof Pointer pointer) {
            return pointer.size() == 16 || pointer.size() == 32 || pointer.size() == 64
                    || pointer.index() != null && wide(pointer.index());
        }
        if (operand instanceof Masked masked) {
            return masked.operand() != null && wide(masked.operand());
        }
        return false;
    }

    /** Whether the instruction names an xmm register anywhere. */
    static boolean namesXmm(Instruction instruction) {
        for (int i = 0, count = instruction.operandCount(); i < count; i++) {
            if (xmm(instruction.operand(i))) {
                return true;
            }
        }
        return false;
    }

    private static boolean xmm(Operand operand) {
        if (operand instanceof Register register) {
            return register.bank() == X86Registers.XMM;
        }
        if (operand instanceof Pointer pointer) {
            return pointer.index() != null && pointer.index().bank() == X86Registers.XMM;
        }
        return operand instanceof Masked masked && masked.operand() != null && xmm(masked.operand());
    }
}
