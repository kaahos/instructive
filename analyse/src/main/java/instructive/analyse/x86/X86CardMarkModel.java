package instructive.analyse.x86;

import instructive.analyse.CardMarkModel;
import instructive.disassemble.Instruction;
import instructive.disassemble.x86.X86RegisterModel;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@link CardMarkModel} for x86-64, over {@link instructive.disassemble.x86.X86Disassembler}'s
 * Intel syntax. C2's card mark is:
 * <pre>
 * lea r8, [rsi + 4*r8 + 0x10]
 * mov dword ptr [r8], r10d          // the reference store
 * shr r8, 0x9                       // the card's index
 * mov byte ptr [r14 + r8], r12b     // dirty it: r14 holds the card table's base
 * </pre>
 * where {@code r12} is the compressed oop base, zero with zero-based compressed oops, and
 * otherwise an immediate 0 is stored. With {@code -XX:+UseCondCardMark}:
 * <pre>
 * shr rsi, 0x9
 * movabs rax, base
 * add rax, rsi
 * cmp byte ptr [rax], 0x0
 * je done                           // already dirty
 * mov byte ptr [rax], r12b
 * </pre>
 */
public final class X86CardMarkModel implements CardMarkModel {

    private static final Pattern BYTE = Pattern.compile("byte ptr \\[([^\\]]*)\\]");
    private static final Pattern WORD = Pattern.compile("\\b[a-z][a-z0-9]*\\b");
    private static final Pattern WIDE = Pattern.compile("r(ax|bx|cx|dx|si|di|bp|8|9|1[0-4])");
    private static final Pattern IMMEDIATE = Pattern.compile("0x[0-9a-f]+|\\d+");
    private static final Pattern STACK_FENCE = Pattern.compile("\\w+ ptr \\[rsp(?: [+-] 0x[0-9a-f]+)?\\], 0x0");

    // One matcher per pattern, reset for each instruction rather than built for it: a
    // Matcher allocates its group and local arrays. An instance isn't thread-safe, then;
    // each Analysis has its own.
    private final Matcher byteMatcher = BYTE.matcher("");
    private final Matcher wordMatcher = WORD.matcher("");
    private final Matcher wideMatcher = WIDE.matcher("");
    private final Matcher immediateMatcher = IMMEDIATE.matcher("");
    private final Matcher stackFenceMatcher = STACK_FENCE.matcher("");

    @Override
    public Optional<Operation> describe(Instruction instruction) {
        String mnemonic = instruction.mnemonic();
        List<String> operands = X86RegisterModel.split(instruction.operands());
        switch (mnemonic) {
            case "shr" -> {
                if (operands.size() == 2 && wideMatcher.reset(operands.get(0)).matches() && immediateMatcher.reset(operands.get(1)).matches()) {
                    int shift = Integer.decode(operands.get(1));
                    if (shift >= 7 && shift <= 10) {
                        return Optional.of(new CardIndex(X86RegisterModel.canonical(operands.get(0)), shift));
                    }
                    if (shift >= 20 && shift <= 29) {
                        return Optional.of(new RegionShift(X86RegisterModel.canonical(operands.get(0)), shift));
                    }
                }
                return Optional.empty();
            }
            case "mov" -> {
                if (operands.size() != 2) {
                    return Optional.empty();
                }
                // A zero byte: an immediate, or the zero compressed oop base in r12.
                List<String> address = address(operands.get(0));
                String value = operands.get(1);
                if (!address.isEmpty() && (value.equals("0x0") || value.equals("r12b"))) {
                    return Optional.of(new CardStore(address));
                }
                if (wideMatcher.reset(operands.get(0)).matches() && wideMatcher.reset(value).matches()) {
                    return Optional.of(new Move(X86RegisterModel.canonical(value)));
                }
                return Optional.empty();
            }
            case "cmp", "movzx", "movsx" -> {
                // "cmp byte ptr [rax], 0x0", "movzx eax, byte ptr [rax]"
                for (String operand : operands) {
                    List<String> address = address(operand);
                    if (!address.isEmpty()) {
                        OptionalLong value = mnemonic.equals("cmp") && immediateMatcher.reset(operands.get(1)).matches()
                                ? OptionalLong.of(Long.decode(operands.get(1))) : OptionalLong.empty();
                        return Optional.of(new CardCheck(address, value));
                    }
                }
                return Optional.empty();
            }
            case "xor" -> {
                // "xor r14, r13", not a zeroing idiom
                if (operands.size() == 2 && wideMatcher.reset(operands.get(0)).matches() && wideMatcher.reset(operands.get(1)).matches()
                        && !operands.get(0).equals(operands.get(1))) {
                    return Optional.of(new Xor(List.of(X86RegisterModel.canonical(operands.get(0)),
                            X86RegisterModel.canonical(operands.get(1)))));
                }
                return Optional.empty();
            }
            case "mfence" -> {
                return Optional.of(new Fence());
            }
            case "lock add", "lock or" -> {
                // "lock add dword ptr [rsp - 0x40], 0x0": HotSpot's StoreLoad fence
                return stackFenceMatcher.reset(instruction.operands()).matches()
                        ? Optional.of(new Fence()) : Optional.empty();
            }
            case "add" -> {
                if (operands.size() != 2 || !wideMatcher.reset(operands.get(0)).matches()) {
                    return Optional.empty();
                }
                List<String> sources = new ArrayList<>(List.of(X86RegisterModel.canonical(operands.get(0))));
                if (wideMatcher.reset(operands.get(1)).matches()) {
                    sources.add(X86RegisterModel.canonical(operands.get(1)));
                }
                return Optional.of(new Add(sources));
            }
            case "lea" -> {
                if (operands.size() != 2 || !wideMatcher.reset(operands.get(0)).matches()) {
                    return Optional.empty();
                }
                List<String> sources = registers(operands.get(1));
                return sources.isEmpty() ? Optional.empty() : Optional.of(new Add(sources));
            }
            default -> {
                return Optional.empty();
            }
        }
    }

    // The registers addressing a byte in memory, or none if the operand isn't one.
    private List<String> address(String operand) {
        Matcher memory = byteMatcher.reset(operand);
        return memory.matches() ? registers(memory.group(1)) : List.of();
    }

    private List<String> registers(String text) {
        List<String> registers = new ArrayList<>();
        Matcher words = wordMatcher.reset(text);
        while (words.find()) {
            String register = X86RegisterModel.canonical(words.group());
            if (register != null) {
                registers.add(register);
            }
        }
        return registers;
    }
}
