package instructive.analyse.x86;

import instructive.analyse.AllocationModel;
import instructive.disassemble.Instruction;
import instructive.disassemble.x86.X86RegisterModel;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@link AllocationModel} for x86-64, over {@link instructive.disassemble.x86.X86Disassembler}'s
 * Intel syntax. HotSpot keeps the current thread in {@code r15}. C2's TLAB allocation is:
 * <pre>
 * mov rax, qword ptr [r15 + 0x1c8]     // the TLAB's top
 * mov r10, rax
 * add r10, 0x10                        // plus the object's size (lea r10, [rax + 0x10] is also accepted)
 * cmp r10, qword ptr [r15 + 0x1d8]     // its end
 * jae slow
 * mov qword ptr [r15 + 0x1c8], r10     // the new top
 * </pre>
 * with the offsets varying by JDK. Only 64-bit registers carry pointers, so only their
 * moves, adds and compares count.
 */
public final class X86AllocationModel implements AllocationModel {

    // "qword ptr [r15 + 0x1c8]", "qword ptr [r15]"
    private static final Pattern THREAD_FIELD = Pattern.compile("qword ptr \\[r15(?: \\+ (0x[0-9a-f]+))?\\]");
    // "[rax + 0x10]", "[rax + rbx + 0x10]", "[rax + 8*rbx + 0x10]"
    private static final Pattern ADDRESS = Pattern.compile("\\[([a-z]\\w*)(?: \\+ (?:\\d\\*)?([a-z]\\w*))?(?: \\+ (0x[0-9a-f]+))?\\]");
    private static final Pattern IMMEDIATE = Pattern.compile("0x[0-9a-f]+|\\d+");
    private static final Pattern WIDE = Pattern.compile("r(ax|bx|cx|dx|si|di|bp|8|9|1[0-4])");

    // One matcher per pattern, reset for each instruction rather than built for it: a
    // Matcher allocates its group and local arrays. An instance isn't thread-safe, then;
    // each Analysis has its own.
    private final Matcher threadFieldMatcher = THREAD_FIELD.matcher("");
    private final Matcher addressMatcher = ADDRESS.matcher("");
    private final Matcher immediateMatcher = IMMEDIATE.matcher("");
    private final Matcher wideMatcher = WIDE.matcher("");

    @Override
    public Optional<Operation> describe(Instruction instruction) {
        String mnemonic = instruction.mnemonic();
        List<String> operands = X86RegisterModel.split(instruction.operands());
        if (operands.size() != 2) {
            return Optional.empty();
        }
        String first = operands.get(0);
        String second = operands.get(1);
        switch (mnemonic) {
            case "mov" -> {
                Matcher store = threadFieldMatcher.reset(first);
                if (store.matches() && wide(second)) {
                    return Optional.of(new ThreadStore(offset(store), X86RegisterModel.canonical(second)));
                }
                Matcher load = threadFieldMatcher.reset(second);
                if (load.matches() && wide(first)) {
                    return Optional.of(new ThreadLoad(offset(load)));
                }
                return wide(first) && wide(second) ? Optional.of(new Move(X86RegisterModel.canonical(second))) : Optional.empty();
            }
            case "add" -> {
                if (!wide(first)) {
                    return Optional.empty();
                }
                String destination = X86RegisterModel.canonical(first);
                if (immediateMatcher.reset(second).matches()) {
                    return Optional.of(new Bump(List.of(destination), OptionalLong.of(Long.decode(second))));
                }
                return wide(second)
                        ? Optional.of(new Bump(List.of(destination, X86RegisterModel.canonical(second)), OptionalLong.empty()))
                        : Optional.empty();
            }
            case "lea" -> {
                Matcher address = addressMatcher.reset(second);
                if (!wide(first) || !address.matches() || X86RegisterModel.canonical(address.group(1)) == null) {
                    return Optional.empty();
                }
                List<String> sources = new ArrayList<>();
                sources.add(X86RegisterModel.canonical(address.group(1)));
                if (address.group(2) != null) {
                    // An index register: a size computed at run time.
                    String index = X86RegisterModel.canonical(address.group(2));
                    if (index == null) {
                        return Optional.empty();
                    }
                    sources.add(index);
                    return Optional.of(new Bump(sources, OptionalLong.empty()));
                }
                long size = address.group(3) == null ? 0 : Long.decode(address.group(3));
                return Optional.of(new Bump(sources, OptionalLong.of(size)));
            }
            case "cmp" -> {
                if (!wide(first)) {
                    return Optional.empty();
                }
                Matcher field = threadFieldMatcher.reset(second);
                if (field.matches()) {
                    return Optional.of(new Compare(List.of(X86RegisterModel.canonical(first)), OptionalLong.of(offset(field))));
                }
                return wide(second)
                        ? Optional.of(new Compare(List.of(X86RegisterModel.canonical(first), X86RegisterModel.canonical(second)),
                                OptionalLong.empty()))
                        : Optional.empty();
            }
            default -> {
                return Optional.empty();
            }
        }
    }

    private static long offset(Matcher field) {
        return field.group(1) == null ? 0 : Long.decode(field.group(1));
    }

    // A 64-bit general register other than the thread register.
    private boolean wide(String operand) {
        return wideMatcher.reset(operand).matches();
    }
}
