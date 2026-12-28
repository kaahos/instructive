package instructive.analyse.aarch64;

import instructive.analyse.CheckModel;
import instructive.disassemble.Instruction;
import instructive.disassemble.InstructionKind;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@link CheckModel} for AArch64, over {@link instructive.disassemble.aarch64.Aarch64Disassembler}'s
 * text. C2's checks and failure paths:
 * <pre>
 * cbz w13, throw              // null check
 * cmp w12, w15                // range check: index against length
 * b.hs throw
 * ...
 * throw:
 * ldp x29, x30, [sp, #0x10]   // pop the frame
 * add sp, sp, #0x20
 * b StubRoutines::forward_exception
 * trap:
 * mov w1, #-0x1c              // the trap's request
 * bl uncommon_trap
 * </pre>
 * A compressed oop is decoded with {@code lsl}, {@code add} (of the heap base) or
 * {@code mov}.
 */
public final class Aarch64CheckModel implements CheckModel {

    private static final Pattern TRAP_REQUEST = Pattern.compile("w1, #(-0x[0-9a-f]+|-\\d+)");
    private static final Pattern COMPARE = Pattern.compile("[wx](\\d+), [wx](\\d+)");
    private static final Pattern BASE = Pattern.compile("\\[[wx](\\d+)\\b");

    // One matcher per pattern, reset for each instruction rather than built for it: a
    // Matcher allocates its group and local arrays. An instance isn't thread-safe, then;
    // each Analysis has its own.
    private final Matcher trapRequestMatcher = TRAP_REQUEST.matcher("");
    private final Matcher compareMatcher = COMPARE.matcher("");
    private final Matcher baseMatcher = BASE.matcher("");
    private static final Set<String> UNSIGNED = Set.of("b.hs", "b.hi", "b.ls", "b.lo");
    private static final Set<String> DERIVING = Set.of("lsl", "add", "mov");

    @Override
    public OptionalInt zeroTest(List<Instruction> code, int branch) {
        String mnemonic = code.get(branch).mnemonic();
        return mnemonic.equals("cbz") || mnemonic.equals("cbnz") ? OptionalInt.of(branch) : OptionalInt.empty();
    }

    @Override
    public Optional<List<String>> unsignedCompare(List<Instruction> code, int branch) {
        if (branch == 0 || !UNSIGNED.contains(code.get(branch).mnemonic())) {
            return Optional.empty();
        }
        Instruction compare = code.get(branch - 1);
        Matcher operands = compareMatcher.reset(compare.operands());
        if (!compare.mnemonic().equals("cmp") || !operands.matches()) {
            return Optional.empty();
        }
        return Optional.of(List.of("x" + operands.group(1), "x" + operands.group(2)));
    }

    @Override
    public OptionalInt trapRequest(Instruction instruction) {
        if (!instruction.mnemonic().equals("mov") || !instruction.operands().startsWith("w1, #-")) {
            return OptionalInt.empty();
        }
        Matcher request = trapRequestMatcher.reset(instruction.operands());
        if (!request.matches()) {
            return OptionalInt.empty();
        }
        return OptionalInt.of(Long.decode(request.group(1)).intValue());
    }

    @Override
    public boolean popsFrame(Instruction instruction) {
        return instruction.mnemonic().equals("ldp") && instruction.operands().startsWith("x29, x30, [sp");
    }

    @Override
    public Set<String> dereferences(Instruction instruction) {
        if (instruction.kind() != InstructionKind.LOAD && instruction.kind() != InstructionKind.STORE) {
            return Set.of();
        }
        Matcher base = baseMatcher.reset(instruction.operands());
        return base.find() ? Set.of("x" + base.group(1)) : Set.of();
    }

    @Override
    public boolean derivesAddress(Instruction instruction) {
        return DERIVING.contains(instruction.mnemonic());
    }
}
