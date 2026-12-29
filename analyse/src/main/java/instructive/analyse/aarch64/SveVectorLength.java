package instructive.analyse.aarch64;

import instructive.analyse.ControlFlowGraph;
import instructive.disassemble.Instruction;
import instructive.disassemble.Operand;
import instructive.disassemble.Operand.Immediate;
import instructive.disassemble.Operand.Memory;
import instructive.disassemble.Operand.Register;
import instructive.disassemble.Operand.RegisterList;
import instructive.disassemble.Operand.Shift;
import instructive.disassemble.RegisterModel;
import instructive.disassemble.aarch64.Aarch64Operands;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * SVE's vector length, inferred from code C2 compiled. SVE instructions don't encode it (the
 * same code runs on 128- to 2048-bit vectors), but C2 compiles for one length, {@code
 * MaxVectorSize}, so its constants do: where a recording has that flag, it is the answer,
 * and this is the fallback.
 *
 * <p>Two kinds of evidence, from contiguous loads and stores of whole vectors ({@code ld1d
 * { z16.d }, p7/z, [x12]}, all lanes active as C2 predicates them):
 * <ul>
 *   <li>{@link Method#STRIDE}: an unrolled loop accesses one array at offsets one vector
 *       apart, as {@code add x12, x11, #0x10}, {@code add x12, x11, #0x30}... before each
 *       access: the offsets' greatest common difference from one base is the length (scaled
 *       by register over memory element size, for extending loads).
 *   <li>{@link Method#STEP}: a loop that isn't unrolled accesses each array once per
 *       iteration, so a vector covers what the induction variable steps over: the step of
 *       the register the latch compares ({@code add w11, w11, #0x4}), in elements of the
 *       size it is scaled by as an index ({@code sbfiz x10, x11, #3, #32}: 8 bytes).
 * </ul>
 * Each candidate must be a power of two from 16 to 256 bytes. Candidates vote, the most
 * common wins, and of equals the larger.
 */
public final class SveVectorLength {
    /** Where the length came from. */
    public enum Method {
        /** Offsets of an unrolled loop's accesses to one array. */
        STRIDE("the offsets between unrolled SVE accesses"),
        /** The induction step of a loop accessing each array once per iteration. */
        STEP("the induction step of a loop with one SVE access per array");

        private final String description;

        Method(String description) {
            this.description = description;
        }

        /** In words, for a report. */
        public String description() {
            return description;
        }
    }

    /**
     * An inferred length.
     *
     * @param bytes  the vector length in bytes
     * @param method the evidence of the most votes for it
     * @param votes  how many accesses or loops gave this length
     * @param others how many gave another
     */
    public record Inference(int bytes, Method method, int votes, int others) {}

    private static final Pattern ACCESS_MNEMONIC = Pattern.compile("(?:ld1|ldnt1|ldnf1|ldff1|st1|stnt1)s?([bhwd])");

    private SveVectorLength() {}

    /** Whether the code uses SVE vector registers at all. */
    public static boolean usesSve(List<Instruction> code) {
        for (Instruction instruction : code) {
            if (instruction.hasOperandList() && Aarch64Operands.vectorBytes(instruction) == Aarch64Operands.SCALABLE) {
                return true;
            }
        }
        return false;
    }

    // A contiguous access of whole vectors: its base and, for a register offset, the index
    // and its shift; the ratio of register element to memory element size.
    private record Access(String base, String index, int shift, int registerSize, int memorySize) {}

    // "ld1d { z16.d }, p7/z, [x12]", "[x12, #0, mul vl]", "[x12, x13, lsl #3]"
    private static Optional<Access> access(Instruction instruction) {
        if (!instruction.hasOperandList() || instruction.operandCount() != 3
                || !(instruction.operand(0) instanceof RegisterList list) || list.lane() >= 0
                || list.registers().length != 1 || !(instruction.operand(1) instanceof Register predicate)
                || predicate.bank() != 'p' || !predicate.name().startsWith("p") || predicate.name().startsWith("pn")
                || !(predicate.suffix().isEmpty() || predicate.suffix().equals("/z"))
                || !(instruction.operand(2) instanceof Memory memory) || memory.preIndexed()
                || !(Aarch64Operands.isX(memory.base()) || Aarch64Operands.is(memory.base(), "sp"))) {
            return Optional.empty();
        }
        Register vector = list.registers()[0];
        if (vector.bank() != 'z' || vector.suffix().length() != 2 || "bhsd".indexOf(vector.suffix().charAt(1)) < 0) {
            return Optional.empty();
        }
        Matcher mnemonic = ACCESS_MNEMONIC.matcher(instruction.mnemonic().toLowerCase(Locale.ROOT));
        if (!mnemonic.matches()) {
            return Optional.empty();
        }
        String index = null;
        int shift = 0;
        Operand offset = memory.offset();
        Operand extend = memory.extend();
        if (offset instanceof Immediate immediate) {
            // Only "#0, mul vl", as LLVM never prints: "#0x0" is the same.
            if (!(immediate.isInteger() && immediate.value() == 0 && extend instanceof Shift times
                    && times.operation().equals("mul vl"))) {
                return Optional.empty();
            }
        } else if (offset != null) {
            if (!Aarch64Operands.isX(offset)) {
                return Optional.empty();
            }
            index = ((Register) offset).name();
            if (extend != null) {
                if (!(extend instanceof Shift lsl && lsl.operation().equals("lsl") && lsl.amount() != null
                        && lsl.amount().format() == Immediate.DECIMAL && lsl.amount().value() >= 0
                        && lsl.amount().value() <= 9)) {
                    return Optional.empty();
                }
                shift = (int) lsl.amount().value();
            }
        } else if (extend != null) {
            return Optional.empty();
        }
        int memorySize = size(mnemonic.group(1).charAt(0));
        int registerSize = size(vector.suffix().charAt(1));
        if (memorySize > registerSize) {
            return Optional.empty();
        }
        return Optional.of(new Access(memory.base().name(), index, shift, registerSize, memorySize));
    }

    private static int size(char element) {
        return switch (element) {
            case 'b' -> 1;
            case 'h' -> 2;
            case 'w', 's' -> 4;
            default -> 8;
        };
    }

    // A register's value as an offset from another register's value at a point in the block.
    private record Offset(String root, int version, long offset) {}

    private record Base(String root, int version, int registerSize, int memorySize) {}

    /** The vector length the code implies, if any of it does. */
    public static Optional<Inference> infer(ControlFlowGraph controlFlow, RegisterModel registers) {
        List<Instruction> code = controlFlow.instructions();
        Map<Integer, Integer> strideVotes = new HashMap<>();
        Map<Integer, Integer> stepVotes = new HashMap<>();
        Set<Integer> loopsWithStrides = new HashSet<>();
        for (ControlFlowGraph.BasicBlock block : controlFlow.blocks()) {
            Map<String, Integer> version = new HashMap<>();
            Map<String, Offset> offsets = new HashMap<>();
            Map<Base, Set<Long>> accessed = new HashMap<>();
            for (int i = block.start(); i < block.end(); i++) {
                Instruction instruction = code.get(i);
                Optional<Access> access = access(instruction);
                if (access.isPresent() && access.get().index() == null) {
                    String base = access.get().base();
                    Offset at = offsets.getOrDefault(base, new Offset(base, version.getOrDefault(base, -1), 0));
                    accessed.computeIfAbsent(new Base(at.root(), at.version(), access.get().registerSize(),
                            access.get().memorySize()), b -> new TreeSet<>()).add(at.offset());
                }
                Optional<Map.Entry<String, Offset>> moved = offsetMove(instruction, version, offsets);
                for (String written : registers.usage(instruction).writes()) {
                    version.put(written, i);
                    offsets.remove(written);
                }
                moved.ifPresent(entry -> offsets.put(entry.getKey(), entry.getValue()));
            }
            for (Map.Entry<Base, Set<Long>> entry : accessed.entrySet()) {
                List<Long> sorted = new ArrayList<>(entry.getValue());
                if (sorted.size() < 2) {
                    continue;
                }
                long gcd = 0;
                for (int k = 1; k < sorted.size(); k++) {
                    gcd = gcd(gcd, sorted.get(k) - sorted.get(0));
                }
                long bytes = gcd * entry.getKey().registerSize() / entry.getKey().memorySize();
                if (plausible(bytes)) {
                    strideVotes.merge((int) bytes, 1, Integer::sum);
                    loopsWithStrides.add(controlFlow.innermostLoop(block.index()));
                }
            }
        }
        for (int loop = 0; loop < controlFlow.loops().size(); loop++) {
            if (!loopsWithStrides.contains(loop)) {
                step(controlFlow, loop).ifPresent(bytes -> stepVotes.merge(bytes, 1, Integer::sum));
            }
        }
        Map<Integer, Integer> votes = new HashMap<>(strideVotes);
        stepVotes.forEach((bytes, count) -> votes.merge(bytes, count, Integer::sum));
        if (votes.isEmpty()) {
            return Optional.empty();
        }
        int best = -1;
        for (Map.Entry<Integer, Integer> entry : votes.entrySet()) {
            if (best < 0 || entry.getValue() > votes.get(best) || entry.getValue().equals(votes.get(best))
                    && entry.getKey() > best) {
                best = entry.getKey();
            }
        }
        int total = votes.values().stream().mapToInt(Integer::intValue).sum();
        Method method = strideVotes.getOrDefault(best, 0) >= stepVotes.getOrDefault(best, 0) ? Method.STRIDE
                : Method.STEP;
        return Optional.of(new Inference(best, method, votes.get(best), total - votes.get(best)));
    }

    // add/sub of an immediate, or mov, of 64-bit registers: the result as an offset of a root.
    // "add x12, x11, #0x10", "sub x12, x11, #0x1, lsl #12", "mov x12, x11"
    private static Optional<Map.Entry<String, Offset>> offsetMove(Instruction instruction,
            Map<String, Integer> version, Map<String, Offset> offsets) {
        String mnemonic = instruction.mnemonic().toLowerCase(Locale.ROOT);
        if (!mnemonic.equals("add") && !mnemonic.equals("sub") && !mnemonic.equals("mov")
                || !instruction.hasOperandList()) {
            return Optional.empty();
        }
        int count = instruction.operandCount();
        if (count < 2 || count > 4 || !isXOrSp(instruction.operand(0)) || !isXOrSp(instruction.operand(1))
                || mnemonic.equals("mov") != (count == 2)) {
            return Optional.empty();
        }
        long amount = 0;
        if (count >= 3) {
            if (!Aarch64Operands.isInteger(instruction.operand(2))) {
                return Optional.empty();
            }
            int shift = 0;
            if (count == 4) {
                if (!(instruction.operand(3) instanceof Shift lsl && lsl.operation().equals("lsl")
                        && lsl.amount() != null && lsl.amount().value() == 12)) {
                    return Optional.empty();
                }
                shift = 12;
            }
            amount = Aarch64Operands.value(instruction.operand(2)) << shift;
        }
        if (mnemonic.equals("sub")) {
            amount = -amount;
        }
        String source = ((Register) instruction.operand(1)).name();
        Offset from = offsets.getOrDefault(source, new Offset(source, version.getOrDefault(source, -1), 0));
        String destination = ((Register) instruction.operand(0)).name();
        return Optional.of(Map.entry(destination, new Offset(from.root(), from.version(), from.offset() + amount)));
    }

    private static boolean isXOrSp(Operand operand) {
        return Aarch64Operands.isX(operand) || Aarch64Operands.is(operand, "sp");
    }

    // A loop accessing each array once per iteration: the bytes its induction step covers.
    private static Optional<Integer> step(ControlFlowGraph controlFlow, int loop) {
        List<Instruction> code = controlFlow.instructions();
        ControlFlowGraph.Loop l = controlFlow.loops().get(loop);
        BitSet blocks = l.blocks();
        List<Access> accesses = new ArrayList<>();
        for (int b = blocks.nextSetBit(0); b >= 0; b = blocks.nextSetBit(b + 1)) {
            ControlFlowGraph.BasicBlock block = controlFlow.blocks().get(b);
            for (int i = block.start(); i < block.end(); i++) {
                access(code.get(i)).ifPresent(accesses::add);
            }
        }
        if (accesses.isEmpty()) {
            return Optional.empty();
        }
        // The latch's compare: the register it tests, written in the loop by a step.
        String counter = null;
        for (int b = blocks.nextSetBit(0); b >= 0 && counter == null; b = blocks.nextSetBit(b + 1)) {
            ControlFlowGraph.BasicBlock block = controlFlow.blocks().get(b);
            if (!block.hasSuccessor(l.header())) {
                continue;
            }
            for (int i = block.end() - 2; i >= block.start(); i--) {
                String mnemonic = code.get(i).mnemonic().toLowerCase(Locale.ROOT);
                if (mnemonic.equals("cmp") || mnemonic.equals("cmn") || mnemonic.equals("subs")) {
                    // "cmp w11, w12": the register compared first.
                    Instruction compare = code.get(i);
                    if (compare.hasOperandList() && compare.operandCount() >= 2
                            && Aarch64Operands.isGeneral(compare.operand(0))) {
                        counter = ((Register) compare.operand(0)).canonical();
                    }
                    break;
                }
            }
        }
        if (counter == null) {
            return Optional.empty();
        }
        long step = 0;
        int scale = -1;
        for (int b = blocks.nextSetBit(0); b >= 0; b = blocks.nextSetBit(b + 1)) {
            ControlFlowGraph.BasicBlock block = controlFlow.blocks().get(b);
            for (int i = block.start(); i < block.end(); i++) {
                Instruction instruction = code.get(i);
                String mnemonic = instruction.mnemonic().toLowerCase(Locale.ROOT);
                if (!instruction.hasOperandList()) {
                    continue;
                }
                int count = instruction.operandCount();
                // "add w11, w11, #0x4"
                if ((mnemonic.equals("add") || mnemonic.equals("sub")) && count == 3
                        && Aarch64Operands.isGeneral(instruction.operand(0)) && Aarch64Operands.isGeneral(instruction.operand(1))
                        && Aarch64Operands.isUnsignedInteger(instruction.operand(2))
                        && ((Register) instruction.operand(0)).canonical().equals(counter)) {
                    if (step != 0) {
                        return Optional.empty();
                    }
                    step = Aarch64Operands.value(instruction.operand(2));
                }
                // "sbfiz x10, x11, #3, #32", "lsl x10, x11, #3"
                if ((mnemonic.equals("sbfiz") || mnemonic.equals("ubfiz") || mnemonic.equals("lsl"))
                        && (count == 3 || count == 4 && isDecimal(instruction.operand(3), 0, Long.MAX_VALUE))
                        && Aarch64Operands.isX(instruction.operand(0)) && Aarch64Operands.isGeneral(instruction.operand(1))
                        && isDecimal(instruction.operand(2), 0, 9)
                        && ((Register) instruction.operand(1)).canonical().equals(counter)) {
                    scale = (int) Aarch64Operands.value(instruction.operand(2));
                }
            }
        }
        for (Access access : accesses) {
            if (access.index() != null && ("x" + access.index().substring(1)).equals(counter)) {
                scale = access.shift();
            }
        }
        if (step <= 0 || scale < 0) {
            return Optional.empty();
        }
        int bytes = -1;
        for (Access access : accesses) {
            if (1 << scale != access.memorySize()) {
                return Optional.empty();
            }
            long length = (step << scale) * access.registerSize() / access.memorySize();
            if (!plausible(length) || bytes >= 0 && bytes != length) {
                return Optional.empty();
            }
            bytes = (int) length;
        }
        return Optional.of(bytes);
    }

    // A decimal immediate from `min` to `max`: "#3".
    private static boolean isDecimal(Operand operand, long min, long max) {
        return operand instanceof Immediate immediate && immediate.format() == Immediate.DECIMAL
                && immediate.value() >= min && immediate.value() <= max;
    }

    private static boolean plausible(long bytes) {
        return bytes >= 16 && bytes <= 256 && Long.bitCount(bytes) == 1;
    }

    private static long gcd(long a, long b) {
        a = Math.abs(a);
        b = Math.abs(b);
        while (b != 0) {
            long t = a % b;
            a = b;
            b = t;
        }
        return a;
    }
}
