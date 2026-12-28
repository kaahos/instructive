package instructive.analyse.aarch64;

import instructive.analyse.InductionModel;
import instructive.disassemble.Instruction;
import instructive.disassemble.InstructionKind;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@link InductionModel} for AArch64, over {@link instructive.disassemble.aarch64.Aarch64Disassembler}'s
 * text. A loop steps its index with {@code add w1, w1, #0x1}, or a pointer by an
 * element's size, and reaches elements through an extended or shifted index
 * ({@code add x10, x11, w13, sxtw #2}, {@code [x1, x2, lsl #2]}), an index scaled by an
 * instruction of its own ({@code sbfiz x10, x29, #2, #32}, which C2 emits when several
 * arrays share an index), or a base register.
 */
public final class Aarch64InductionModel implements InductionModel {

    // A register operand extended or shifted, as an index is: "w13, sxtw #2", "x2, lsl #2".
    private static final Pattern INDEX = Pattern.compile("\\b[wx](\\d+), (?:sxtw|uxtw|sxtx|uxtx|lsl)\\b");
    // An instruction scaling or extending its source on its own, as an index:
    // "sbfiz x10, x29, #2, #32", "lsl x1, x2, #3", "sxtw x1, w2".
    private static final Pattern SCALE = Pattern.compile("[wx]\\d+, [wx](\\d+)(?:, #\\d+)*");
    private static final Set<String> SCALING = Set.of("sbfiz", "ubfiz", "lsl", "sxtw", "uxtw");
    private static final Pattern STEP = Pattern.compile("[wx](\\d+), [wx](\\d+), #(-?0x[0-9a-f]+|-?\\d+)(?:, lsl #12)?");
    private static final Pattern MOVE = Pattern.compile("[wx](\\d+), [wx](\\d+)");
    private static final Pattern BASE = Pattern.compile("\\[([wx]\\d+|sp)\\b");

    // One matcher per pattern, reset for each instruction rather than built for it: a
    // Matcher allocates its group and local arrays. An instance isn't thread-safe, then;
    // each Analysis has its own.
    private final Matcher indexMatcher = INDEX.matcher("");
    private final Matcher scaleMatcher = SCALE.matcher("");
    private final Matcher stepMatcher = STEP.matcher("");
    private final Matcher moveMatcher = MOVE.matcher("");
    private final Matcher baseMatcher = BASE.matcher("");

    @Override
    public Optional<Step> step(Instruction instruction) {
        String mnemonic = instruction.mnemonic();
        Matcher constant = stepMatcher.reset(instruction.operands());
        if (!(mnemonic.equals("add") || mnemonic.equals("sub")) || !constant.matches()) {
            return Optional.empty();
        }
        long amount = Long.decode(constant.group(3));
        if (instruction.operands().endsWith("lsl #12")) {
            amount <<= 12;
        }
        return Optional.of(new Step(mnemonic.equals("add") ? amount : -amount, instruction.operands().startsWith("x")));
    }

    @Override
    public boolean isMove(Instruction instruction) {
        return instruction.mnemonic().equals("mov") && moveMatcher.reset(instruction.operands()).matches();
    }

    @Override
    public Set<String> indexes(Instruction instruction) {
        Set<String> indexes = new HashSet<>();
        Matcher scale = scaleMatcher.reset(instruction.operands());
        if (SCALING.contains(instruction.mnemonic()) && scale.matches()) {
            indexes.add("x" + scale.group(1));
        }
        Matcher index = indexMatcher.reset(instruction.operands());
        while (index.find()) {
            indexes.add("x" + index.group(1));
        }
        return indexes;
    }

    @Override
    public Optional<Access> access(Instruction instruction) {
        if (instruction.kind() != InstructionKind.LOAD && instruction.kind() != InstructionKind.STORE) {
            return Optional.empty();
        }
        Matcher base = baseMatcher.reset(instruction.operands());
        int size = elementSize(instruction);
        if (!base.find() || size == 0) {
            return Optional.empty();
        }
        String register = base.group(1);
        return Optional.of(new Access(register.equals("sp") ? "sp" : "x" + register.substring(1), size));
    }

    // The size of one element a load or store moves (one register of a pair), or 0 if
    // unknown.
    private static int elementSize(Instruction instruction) {
        String mnemonic = instruction.mnemonic();
        if (mnemonic.endsWith("sw")) {
            return 4;
        }
        if (mnemonic.endsWith("b")) {
            return 1;
        }
        if (mnemonic.endsWith("h")) {
            return 2;
        }
        String operands = instruction.operands();
        return switch (operands.isEmpty() ? ' ' : operands.charAt(0)) {
            case 'b' -> 1;
            case 'h' -> 2;
            case 'w', 's' -> 4;
            case 'x', 'd' -> 8;
            case 'q' -> 16;
            default -> 0;
        };
    }
}
