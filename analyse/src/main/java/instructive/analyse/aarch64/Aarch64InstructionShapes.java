package instructive.analyse.aarch64;

import instructive.analyse.InstructionShapes;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * AArch64 instruction shapes. Registers become their class: {@code X}, {@code W} (the
 * stack pointer included, the zero register {@code XZR}/{@code WZR} in the specific
 * shape), {@code B}..{@code Q}, {@code V.4s}, {@code Z.s}, {@code P}, {@code P/m},
 * {@code P.b}, {@code PN}. Immediates ({@code #0x10}, {@code #1.5}), lane indexes and
 * condition codes become {@code #I}, {@code [I]} and {@code C} in the generic shape, and
 * PC-relative addresses {@code L} in both.
 */
public final class Aarch64InstructionShapes implements InstructionShapes {

    // Registers, immediates, PC-relative addresses, lane indexes, trailing conditions.
    private static final Pattern TOKEN = Pattern.compile(
            "(?<![\\w.#])(?:(?<gp>[xw])(?<gpn>\\d+)|(?<zr>[xw]zr)|(?<sp>w?sp)|(?<fp>[bhsdq])(?<fpn>\\d+)"
                    + "|v(?<vn>\\d+)(?<va>\\.\\d*[bhsdq])?|z(?<zn>\\d+)(?<za>\\.[bhsdq])?"
                    + "|p(?<pn>n)?(?<pnn>\\d+)(?<pa>/[mz]|\\.[bhsdq])?)(?![\\w])"
                    + "|#(?<imm>-?(?:0x[0-9a-f]+|\\d+(?:\\.\\d+)?(?:e[+-]?\\d+)?))"
                    + "|(?<![\\w#.])(?<label>-?0x[0-9a-f]+)(?![\\w])"
                    + "|\\[(?<lane>\\d+)\\]"
                    + "|(?<=, )(?<cond>eq|ne|cs|hs|cc|lo|mi|pl|vs|vc|hi|ls|ge|lt|gt|le|al|nv)$");

    @Override
    public String generic(String text) {
        return shape(text, false);
    }

    @Override
    public String specific(String text) {
        return shape(text, true);
    }

    private static String shape(String text, boolean specific) {
        int space = text.indexOf(' ');
        if (space < 0) {
            return text;
        }
        String operands = text.substring(space + 1);
        Map<String, Integer> repeats = specific ? repeats(operands) : new HashMap<>();
        StringBuilder shape = new StringBuilder(text.length()).append(text, 0, space + 1);
        Matcher m = TOKEN.matcher(operands);
        int last = 0;
        while (m.find()) {
            shape.append(operands, last, m.start());
            last = m.end();
            String identity = identity(m);
            if (identity != null || m.group("zr") != null) {
                shape.append(registerClass(m, specific));
                Integer repeat = repeats.get(identity);
                if (repeat != null) {
                    shape.append('\'').append(repeat);
                }
            } else if (m.group("imm") != null) {
                shape.append(specific ? m.group() : "#I");
            } else if (m.group("label") != null) {
                shape.append('L');
            } else if (m.group("lane") != null) {
                shape.append(specific ? m.group() : "[I]");
            } else {
                shape.append(specific ? m.group() : "C");
            }
        }
        return shape.append(operands, last, operands.length()).toString();
    }

    // The registers named more than once, numbered in order of first appearance.
    private static Map<String, Integer> repeats(String operands) {
        Map<String, Integer> counts = new HashMap<>();
        Map<String, Integer> order = new HashMap<>();
        Matcher m = TOKEN.matcher(operands);
        while (m.find()) {
            String identity = identity(m);
            if (identity != null) {
                counts.merge(identity, 1, Integer::sum);
                order.putIfAbsent(identity, order.size());
            }
        }
        Map<String, Integer> repeats = new HashMap<>();
        order.entrySet().stream().filter(e -> counts.get(e.getKey()) > 1)
                .sorted(Map.Entry.comparingByValue())
                .forEach(e -> repeats.put(e.getKey(), repeats.size() + 1));
        return repeats;
    }

    // The architectural register a token names (w0 and x0 are one), or null for anything
    // else, the zero register included: reading it depends on nothing.
    private static String identity(Matcher m) {
        if (m.group("gp") != null) {
            return "r" + m.group("gpn");
        } else if (m.group("sp") != null) {
            return "sp";
        } else if (m.group("fp") != null) {
            return "v" + m.group("fpn");
        } else if (m.group("vn") != null) {
            return "v" + m.group("vn");
        } else if (m.group("zn") != null) {
            return "v" + m.group("zn");
        } else if (m.group("pnn") != null) {
            return "p" + m.group("pnn");
        }
        return null;
    }

    private static String registerClass(Matcher m, boolean specific) {
        if (m.group("gp") != null) {
            return m.group("gp").equals("x") ? "X" : "W";
        } else if (m.group("zr") != null) {
            String wide = m.group("zr").startsWith("x") ? "X" : "W";
            return specific ? wide + "ZR" : wide;
        } else if (m.group("sp") != null) {
            return m.group("sp").equals("sp") ? "X" : "W";
        } else if (m.group("fp") != null) {
            return m.group("fp").toUpperCase();
        } else if (m.group("vn") != null) {
            return m.group("va") == null ? "V" : "V" + m.group("va");
        } else if (m.group("zn") != null) {
            return m.group("za") == null ? "Z" : "Z" + m.group("za");
        }
        return (m.group("pn") != null ? "PN" : "P") + (m.group("pa") == null ? "" : m.group("pa"));
    }
}
