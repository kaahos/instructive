package instructive.analyse.x86;

import instructive.disassemble.x86.X86RegisterModel;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A memory operand in {@link instructive.disassemble.x86.X86Disassembler}'s Intel syntax,
 * {@code dword ptr [rsi + 4*rcx + 0x10]}: its registers by canonical name.
 *
 * @param base  the base register, or null if there is none ({@code [8*r11 + 0xc]})
 * @param index the index register, or null if there is none
 * @param scale the index's scale, 1 if it has none
 * @param displacement the constant added
 * @param size  the size of the access in bytes, from its {@code ptr} keyword, or 0 if it
 *              has none ({@code lea}'s, {@code nop}'s)
 */
record X86Address(String base, String index, int scale, long displacement, int size) {

    private static final Pattern MEMORY = Pattern.compile("(?:(\\w+) ptr )?(?:\\w+:)?\\[([^\\]]*)\\]");
    private static final Pattern SCALED = Pattern.compile("([1248])\\*(\\w+)");
    private static final Pattern TERM = Pattern.compile("(?:^| ([+-]) )([^ ]+)");

    /** The memory operand of {@code operand}, if it is one this can read. */
    static Optional<X86Address> parse(String operand) {
        Matcher memory = MEMORY.matcher(operand);
        if (!memory.matches()) {
            return Optional.empty();
        }
        String base = null;
        String index = null;
        int scale = 1;
        long displacement = 0;
        Matcher terms = TERM.matcher(memory.group(2));
        // One matcher for every term, not one each.
        Matcher scaled = SCALED.matcher("");
        while (terms.find()) {
            String term = terms.group(2);
            scaled.reset(term);
            if (scaled.matches()) {
                index = X86RegisterModel.canonical(scaled.group(2));
                scale = Integer.parseInt(scaled.group(1));
                if (index == null) {
                    return Optional.empty();
                }
            } else if (Character.isDigit(term.charAt(0))) {
                long value = Long.decode(term);
                displacement += "-".equals(terms.group(1)) ? -value : value;
            } else {
                // A register: the base, or an unscaled index after it. RIP-relative
                // operands have no register this model tracks.
                String register = X86RegisterModel.canonical(term);
                if (register == null) {
                    return Optional.empty();
                }
                if (base == null) {
                    base = register;
                } else {
                    index = register;
                }
            }
        }
        return Optional.of(new X86Address(base, index, scale, displacement, size(memory.group(1))));
    }

    /** Whether {@code operand} is a general purpose register, of any width. */
    static boolean isGeneralRegister(String operand) {
        String register = X86RegisterModel.canonical(operand);
        return register != null && !register.startsWith("xmm") && !register.startsWith("k");
    }

    private static int size(String keyword) {
        if (keyword == null) {
            return 0;
        }
        return switch (keyword) {
            case "byte" -> 1;
            case "word" -> 2;
            case "dword" -> 4;
            case "qword" -> 8;
            case "xmmword" -> 16;
            case "ymmword" -> 32;
            case "zmmword" -> 64;
            default -> 0;
        };
    }
}
