package instructive.analyse.x86;

import instructive.analyse.BranchModel;
import instructive.disassemble.Instruction;
import instructive.disassemble.InstructionKind;
import instructive.disassemble.x86.X86RegisterModel;
import java.util.List;
import java.util.Set;

/**
 * {@link BranchModel} for x86-64, over {@link instructive.disassemble.x86.X86Disassembler}'s
 * Intel syntax. Every {@code jcc} tests the flags, which compares, tests and most
 * arithmetic set; moves, {@code lea}, {@code cmov} and {@code setcc} leave them alone.
 * Loads are often folded into other instructions ({@code cmp ecx, dword ptr [...]},
 * {@code add eax, dword ptr [...]}), so any instruction reading a memory operand loads.
 */
public final class X86BranchModel implements BranchModel {

    private static final Set<String> FLAG_SETTERS = Set.of(
            "cmp", "test", "add", "sub", "adc", "sbb", "and", "or", "xor", "inc", "dec", "neg",
            "shl", "sal", "shr", "sar", "rol", "ror", "rcl", "rcr", "shld", "shrd", "imul", "mul",
            "bt", "bts", "btr", "btc", "bsf", "bsr", "popcnt", "lzcnt", "tzcnt", "andn", "blsi", "blsr", "blsmsk",
            "bextr", "bzhi", "cmpxchg", "xadd", "ptest", "vptest", "ucomiss", "ucomisd", "comiss", "comisd",
            "vucomiss", "vucomisd", "vcomiss", "vcomisd");

    @Override
    public boolean testsRegister(Instruction branch) {
        return false;
    }

    @Override
    public boolean setsFlags(Instruction instruction) {
        String mnemonic = instruction.mnemonic();
        return FLAG_SETTERS.contains(mnemonic.startsWith("lock ") ? mnemonic.substring("lock ".length()) : mnemonic);
    }

    @Override
    public boolean loads(Instruction instruction) {
        return readsMemory(instruction);
    }

    // Whether an instruction reads a memory operand: anything with one that isn't a
    // plain store to it, an address computation or a hint.
    static boolean readsMemory(Instruction instruction) {
        InstructionKind kind = instruction.kind();
        if (kind == InstructionKind.LOAD) {
            return true;
        }
        if (kind == InstructionKind.STORE || kind == InstructionKind.PREFETCH || kind == InstructionKind.UNKNOWN) {
            return false;
        }
        String mnemonic = instruction.mnemonic();
        if (mnemonic.equals("lea") || mnemonic.equals("nop")) {
            return false;
        }
        List<String> operands = X86RegisterModel.split(instruction.operands());
        return operands.stream().anyMatch(X86RegisterModel::isMemory);
    }
}
