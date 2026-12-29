package instructive.analyse.x86;

import instructive.analyse.InlineCacheModel;
import instructive.disassemble.Instruction;

/**
 * {@link InlineCacheModel} for x86-64, over {@link instructive.disassemble.x86.X86Disassembler}'s
 * Intel syntax. HotSpot's inline cache register is {@code rax}, loaded with a 64-bit
 * immediate so it can be patched:
 * <pre>
 * movabs rax, 0x7ffff818b4b0
 * call ...
 * </pre>
 */
public final class X86InlineCacheModel implements InlineCacheModel {
    @Override
    public boolean loadsInlineCache(Instruction instruction) {
        // "movabs rax, 0x7f0012345678", "mov eax, 0x12345678"
        String mnemonic = instruction.mnemonic();
        return (mnemonic.equals("movabs") || mnemonic.equals("mov")) && instruction.hasOperandList()
                && instruction.operandCount() == 2
                && (X86Operands.is(instruction.operand(0), "rax") || X86Operands.is(instruction.operand(0), "eax"))
                && X86Operands.isImmediate(instruction.operand(1));
    }
}
