package instructive.analyse.aarch64;

import instructive.analyse.BranchModel;
import instructive.disassemble.Instruction;
import instructive.disassemble.InstructionKind;
import java.util.Set;

/**
 * {@link BranchModel} for AArch64, over {@link instructive.disassemble.aarch64.Aarch64Disassembler}'s
 * text. {@code b.cond} tests the flags, set by compares and the {@code s}-suffixed
 * arithmetic, and in SVE loops by integer vector compares ({@code cmpeq}..{@code cmpls}, not
 * the floating-point ones), {@code while*}, {@code ptest} and the flag-setting predicate
 * operations ({@code ands}, {@code movs}, {@code brkas}...); {@code cbz}, {@code cbnz},
 * {@code tbz} and {@code tbnz} test a register.
 */
public final class Aarch64BranchModel implements BranchModel {

    private static final Set<String> FLAG_SETTERS = Set.of(
            "cmp", "cmn", "tst", "subs", "adds", "ands", "bics", "negs", "ngcs", "sbcs", "adcs", "ccmp", "ccmn",
            "fcmp", "fcmpe", "fccmp", "fccmpe",
            // SVE
            "cmpeq", "cmpne", "cmpge", "cmpgt", "cmple", "cmplt", "cmphs", "cmphi", "cmplo", "cmpls",
            "whilelt", "whilele", "whilelo", "whilels", "whilege", "whilegt", "whilehs", "whilehi",
            "ptest", "ptrues", "orrs", "eors", "orns", "nors", "nands", "movs", "nots", "brkas", "brkbs");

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
