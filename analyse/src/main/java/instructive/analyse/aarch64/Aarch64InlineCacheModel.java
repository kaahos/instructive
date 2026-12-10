package instructive.analyse.aarch64;

import instructive.analyse.InlineCacheModel;
import instructive.disassemble.Instruction;
import java.util.Set;
import java.util.regex.Pattern;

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
    private static final Pattern IMMEDIATE_INTO_X9 = Pattern.compile("[wx]9, #-?(?:0x[0-9a-f]+|\\d+)(?:, lsl #\\d+)?");

    @Override
    public boolean loadsInlineCache(Instruction instruction) {
        return MOVES.contains(instruction.mnemonic()) && IMMEDIATE_INTO_X9.matcher(instruction.operands()).matches();
    }
}
