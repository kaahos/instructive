package instructive.analyse.aarch64;

import static instructive.disassemble.aarch64.Aarch64Operands.is;
import static instructive.disassemble.aarch64.Aarch64Operands.isInteger;

import instructive.analyse.InlineCacheModel;
import instructive.disassemble.Instruction;
import instructive.disassemble.Operand.Immediate;
import instructive.disassemble.Operand.Shift;
import java.util.Set;

/**
 * {@link InlineCacheModel} for AArch64, over {@link instructive.disassemble.aarch64.Aarch64Disassembler}'s
 * text. HotSpot's inline cache register is {@code rscratch2}, {@code x9}, and C2 builds
 * the cache's data in it 16 bits at a time:
 * <pre>
 * mov x9, #0x2590
 * movk x9, #0x3409, lsl #16
 * movk x9, #0xffff, lsl #32
 * bl ...
 * </pre>
 */
public final class Aarch64InlineCacheModel implements InlineCacheModel {

    private static final Set<String> MOVES = Set.of("mov", "movz", "movk", "movn");

    @Override
    public boolean loadsInlineCache(Instruction instruction) {
        // "mov x9, #0x2590", "movk x9, #0x3409, lsl #16"
        if (!MOVES.contains(instruction.mnemonic()) || !instruction.hasOperandList()) {
            return false;
        }
        int count = instruction.operandCount();
        return (count == 2 || count == 3 && instruction.operand(2) instanceof Shift shift && shift.operation().equals("lsl")
                        && shift.amount() != null && shift.amount().format() == Immediate.DECIMAL && shift.amount().value() >= 0)
                && (is(instruction.operand(0), "x9") || is(instruction.operand(0), "w9")) && isInteger(instruction.operand(1));
    }
}
