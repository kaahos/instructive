package instructive.analyse.aarch64;

import instructive.analyse.ControlFlowGraph;
import instructive.disassemble.Instruction;
import instructive.disassemble.RegisterModel;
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
    private static final Pattern ACCESS_OPERANDS = Pattern.compile(
            "\\{ z\\d+\\.([bhsd]) }, p\\d+(?:/z)?, \\[(x\\d+|sp)(?:, #(0x0|0), mul vl|, (x\\d+)(?:, lsl #(\\d))?)?]");
    private static final Pattern MOVE_IMMEDIATE = Pattern.compile("(x\\d+|sp), (x\\d+|sp)(?:, #(-?(?:0x[0-9a-f]+|\\d+))"
            + "(?:, lsl #(12))?)?");
    private static final Pattern STEP = Pattern.compile("([wx]\\d+), ([wx]\\d+), #(0x[0-9a-f]+|\\d+)");
    private static final Pattern SCALE = Pattern.compile("x\\d+, [wx](\\d+), #(\\d)(?:, #\\d+)?");
    private static final Pattern COMPARE = Pattern.compile("([wx]\\d+), .*");
    private static final Pattern ANY_Z = Pattern.compile("\\bz\\d+\\b|\\bz\\d+\\.[bhsdq]\\b");

    private SveVectorLength() {}

    /** Whether the code uses SVE vector registers at all. */
    public static boolean usesSve(List<Instruction> code) {
        Matcher z = ANY_Z.matcher("");
        for (Instruction instruction : code) {
            if (z.reset(instruction.operands().toLowerCase(Locale.ROOT)).find()) {
                return true;
            }
        }
        return false;
    }

    // A contiguous access of whole vectors: its base and, for a register offset, the index
    // and its shift; the ratio of register element to memory element size.
    private record Access(String base, String index, int shift, int registerSize, int memorySize) {}

    private static Optional<Access> access(Instruction instruction) {
        Matcher mnemonic = ACCESS_MNEMONIC.matcher(instruction.mnemonic().toLowerCase(Locale.ROOT));
        Matcher operands = ACCESS_OPERANDS.matcher(instruction.operands().toLowerCase(Locale.ROOT));
        if (!mnemonic.matches() || !operands.matches()) {
            return Optional.empty();
        }
        int memory = size(mnemonic.group(1).charAt(0));
        int register = size(operands.group(1).charAt(0));
        if (memory > register) {
            return Optional.empty();
        }
        int shift = operands.group(5) == null ? 0 : Integer.parseInt(operands.group(5));
        return Optional.of(new Access(operands.group(2), operands.group(4), shift, register, memory));
    }

    private static int size(char element) {
        return switch (element) {
            case 'b' -> 1;
            case 'h' -> 2;
            case 'w', 's' -> 4;
            default -> 8;
        };
    }

    private static long parse(String immediate) {
        boolean negative = immediate.startsWith("-");
        String digits = negative ? immediate.substring(1) : immediate;
        long value = digits.startsWith("0x") ? Long.parseLong(digits.substring(2), 16) : Long.parseLong(digits);
        return negative ? -value : value;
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
    private static Optional<Map.Entry<String, Offset>> offsetMove(Instruction instruction,
            Map<String, Integer> version, Map<String, Offset> offsets) {
        String mnemonic = instruction.mnemonic().toLowerCase(Locale.ROOT);
        if (!mnemonic.equals("add") && !mnemonic.equals("sub") && !mnemonic.equals("mov")) {
            return Optional.empty();
        }
        Matcher m = MOVE_IMMEDIATE.matcher(instruction.operands().toLowerCase(Locale.ROOT));
        if (!m.matches() || mnemonic.equals("mov") != (m.group(3) == null)) {
            return Optional.empty();
        }
        long amount = m.group(3) == null ? 0 : parse(m.group(3)) << (m.group(4) == null ? 0 : 12);
        if (mnemonic.equals("sub")) {
            amount = -amount;
        }
        String source = m.group(2);
        Offset from = offsets.getOrDefault(source, new Offset(source, version.getOrDefault(source, -1), 0));
        return Optional.of(Map.entry(m.group(1), new Offset(from.root(), from.version(), from.offset() + amount)));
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
            if (!block.successors().contains(l.header())) {
                continue;
            }
            for (int i = block.end() - 2; i >= block.start(); i--) {
                String mnemonic = code.get(i).mnemonic().toLowerCase(Locale.ROOT);
                if (mnemonic.equals("cmp") || mnemonic.equals("cmn") || mnemonic.equals("subs")) {
                    Matcher m = COMPARE.matcher(code.get(i).operands().toLowerCase(Locale.ROOT));
                    if (m.matches()) {
                        counter = number(m.group(1));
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
                String operands = instruction.operands().toLowerCase(Locale.ROOT);
                Matcher add = STEP.matcher(operands);
                if ((mnemonic.equals("add") || mnemonic.equals("sub")) && add.matches()
                        && number(add.group(1)).equals(counter)) {
                    if (step != 0) {
                        return Optional.empty();
                    }
                    step = parse(add.group(3));
                }
                Matcher scaled = SCALE.matcher(operands);
                if ((mnemonic.equals("sbfiz") || mnemonic.equals("ubfiz") || mnemonic.equals("lsl"))
                        && scaled.matches() && scaled.group(1).equals(counter.substring(1))) {
                    scale = Integer.parseInt(scaled.group(2));
                }
            }
        }
        for (Access access : accesses) {
            if (access.index() != null && number(access.index()).equals(counter)) {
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

    // A register's number with its x name, for comparing w and x views.
    private static String number(String register) {
        return "x" + register.substring(1);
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
