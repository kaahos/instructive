package instructive.analyse.aarch64;

import instructive.analyse.BranchModel;
import instructive.parse.Instruction;
import instructive.parse.InstructionKind;
import java.util.Set;

/**
 * {@link BranchModel} for AArch64, over {@link instructive.parse.aarch64.Aarch64Disassembler}'s
 * text. {@code b.cond} tests the flags, set by compares and the {@code s}-suffixed
 * arithmetic; {@code cbz}, {@code cbnz}, {@code tbz} and {@code tbnz} test a register.
 */
public final class Aarch64BranchModel implements BranchModel {

    private static final Set<String> FLAG_SETTERS = Set.of(
            "cmp", "cmn", "tst", "subs", "adds", "ands", "bics", "negs", "ngcs", "sbcs", "adcs", "ccmp", "ccmn",
            "fcmp", "fcmpe", "fccmp", "fccmpe");

    @Override
    public boolean testsRegister(Instruction branch) {
        return !branch.mnemonic().startsWith("b.");
    }

    @Override
    public boolean setsFlags(Instruction instruction) {
        return FLAG_SETTERS.contains(instruction.mnemonic());
    }

    @Override
    public boolean loads(Instruction instruction) {
        return instruction.kind() == InstructionKind.LOAD;
    }
}
