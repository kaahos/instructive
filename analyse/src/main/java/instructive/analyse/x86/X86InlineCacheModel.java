package instructive.analyse.x86;

import instructive.analyse.InlineCacheModel;
import instructive.disassemble.Instruction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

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

    private static final Pattern IMMEDIATE_INTO_RAX = Pattern.compile("(?:rax|eax), -?(?:0x[0-9a-f]+|\\d+)");

    // One matcher per pattern, reset for each instruction rather than built for it: a
    // Matcher allocates its group and local arrays. An instance isn't thread-safe, then;
    // each Analysis has its own.
    private final Matcher immediateIntoRaxMatcher = IMMEDIATE_INTO_RAX.matcher("");

    @Override
    public boolean loadsInlineCache(Instruction instruction) {
        String mnemonic = instruction.mnemonic();
        return (mnemonic.equals("movabs") || mnemonic.equals("mov")) && immediateIntoRaxMatcher.reset(instruction.operands()).matches();
    }
}
