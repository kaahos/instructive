package instructive.analyse.x86;

import instructive.analyse.InstructionShapes;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * x86-64 instruction shapes, from LLVM's Intel syntax. Registers become their class:
 * {@code R64}, {@code R32}, {@code R16}, {@code R8}, {@code XMM}, {@code YMM},
 * {@code ZMM}, {@code K}, {@code MM}, {@code ST}, {@code SEG}, {@code CR}, {@code DR},
 * {@code TMM}. A memory operand keeps its size ({@code dword ptr}) and becomes
 * {@code [M]} in the generic shape; the specific shape keeps its structure, {@code
 * [B + 8*X + D]} ({@code rip} as itself), which three-component {@code lea}s are costed
 * by. Immediates become {@code I} in the generic shape and branch targets {@code L} in
 * both.
 */
public final class X86InstructionShapes implements InstructionShapes {

    private static final Pattern REGISTER = Pattern.compile(
            "(?<![\\w%])(?:(?<r64>r[a-d]x|r[sd]i|r[sb]p|r(?:[89]|1[0-5])|rip)|(?<r32>e[a-d]x|e[sd]i|e[sb]p|r(?:[89]|1[0-5])d)"
                    + "|(?<r16>[a-d]x|[sd]i|[sb]p|r(?:[89]|1[0-5])w)|(?<r8>[a-d][lh]|[sd]il|[sb]pl|r(?:[89]|1[0-5])b)"
                    + "|(?<vec>[xyz]mm)(?<vecn>\\d+)|k(?<kn>[0-7])|mm(?<mmn>[0-7])|st(?:\\((?<stn>\\d)\\))?"
                    + "|(?<seg>[c-gs]s)|(?<cr>cr\\d+)|(?<dr>dr\\d+)|tmm(?<tmmn>\\d))(?![\\w(])");
    private static final Pattern TOKEN = Pattern.compile(
            "\\[(?<mem>[^\\]]*)\\]|\\{(?<mask>k[0-7])\\}|" + REGISTER.pattern()
                    + "|(?<![\\w.*])(?<imm>-?(?:0x[0-9a-f]+|\\d+))(?![\\w*])");
    private static final Pattern BRANCH = Pattern.compile("(?:.* )?(?:j\\w+|call|loop\\w*|xbegin)");
    private static final Pattern MEMORY_TERM = Pattern.compile("(?:(?<scale>[1248])\\*)?(?<term>\\w+)");
    private static final Map<String, String> FAMILY = families();

    @Override
    public String generic(String text) {
        return shape(text, false);
    }

    @Override
    public String specific(String text) {
        return shape(text, true);
    }

    private static String shape(String text, boolean specific) {
        int operandsStart = operandsStart(text);
        if (operandsStart < 0) {
            return text;
        }
        String operands = text.substring(operandsStart);
        boolean branch = BRANCH.matcher(text.substring(0, operandsStart).trim()).matches();
        Map<String, Integer> repeats = specific ? repeats(operands) : new HashMap<>();
        StringBuilder shape = new StringBuilder(text.length()).append(text, 0, operandsStart);
        Matcher m = TOKEN.matcher(operands);
        int last = 0;
        while (m.find()) {
            shape.append(operands, last, m.start());
            last = m.end();
            if (m.group("mem") != null) {
                shape.append('[').append(specific ? memory(m.group("mem")) : "M").append(']');
            } else if (m.group("mask") != null) {
                shape.append("{K}");
            } else if (m.group("imm") != null) {
                shape.append(branch ? "L" : specific ? m.group("imm") : "I");
            } else {
                shape.append(registerClass(m));
                Integer repeat = repeats.get(identity(m));
                if (repeat != null) {
                    shape.append('\'').append(repeat);
                }
            }
        }
        return shape.append(operands, last, operands.length()).toString();
    }

    // Where the operands start: after the mnemonic and any prefixes before it, at the first
    // word that is an operand, or -1 if there are none. Mnemonics never look like registers.
    private static int operandsStart(String text) {
        int start = 0;
        while (true) {
            int space = text.indexOf(' ', start);
            if (space < 0) {
                return -1;
            }
            start = space + 1;
            String word = text.substring(start, nextSpace(text, start));
            if (!isPrefix(word)) {
                return start;
            }
        }
    }

    private static int nextSpace(String text, int from) {
        int space = text.indexOf(' ', from);
        return space < 0 ? text.length() : space;
    }

    // A word following a prefix that is itself the mnemonic or another prefix.
    private static boolean isPrefix(String word) {
        return !word.isEmpty() && Character.isLetter(word.charAt(0)) && !word.contains(",")
                && !word.endsWith("ptr") && !word.contains("[") && !word.contains(":")
                && !REGISTER.matcher(word).matches() && !word.matches("(?:byte|word|dword|qword|tbyte|xmmword|ymmword"
                        + "|zmmword|fword|ptr)");
    }

    private static String memory(String address) {
        String segment = "";
        int colon = address.indexOf(':');
        if (colon >= 0) {
            segment = address.substring(0, colon + 1);
            address = address.substring(colon + 1);
        }
        StringBuilder structure = new StringBuilder();
        Matcher term = MEMORY_TERM.matcher(address);
        while (term.find()) {
            String name = term.group("term");
            String part;
            if (term.group("scale") != null) {
                part = term.group("scale") + "*X";
            } else if (name.equals("rip")) {
                part = "rip";
            } else if (name.equals("riz")) {
                part = "riz";
            } else if (Character.isDigit(name.charAt(0))) {
                part = "D";
            } else {
                part = "B";
            }
            if (structure.length() > 0) {
                structure.append(" + ");
            }
            structure.append(part);
        }
        return segment + structure;
    }

    private static Map<String, Integer> repeats(String operands) {
        Map<String, Integer> counts = new HashMap<>();
        Map<String, Integer> order = new HashMap<>();
        Matcher m = TOKEN.matcher(operands);
        while (m.find()) {
            String identity = m.group("mem") == null && m.group("mask") == null && m.group("imm") == null
                    ? identity(m) : null;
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

    // The architectural register a token names: al, ax, eax and rax are one.
    private static String identity(Matcher m) {
        for (String width : new String[] {"r64", "r32", "r16", "r8"}) {
            String name = m.group(width);
            if (name != null) {
                return FAMILY.getOrDefault(name, name.replaceAll("[dwb]$", ""));
            }
        }
        if (m.group("vecn") != null) {
            return "v" + m.group("vecn");
        }
        return m.group();
    }

    private static String registerClass(Matcher m) {
        if (m.group("r64") != null) {
            return m.group("r64").equals("rip") ? "rip" : "R64";
        } else if (m.group("r32") != null) {
            return "R32";
        } else if (m.group("r16") != null) {
            return "R16";
        } else if (m.group("r8") != null) {
            return "R8";
        } else if (m.group("vec") != null) {
            return m.group("vec").toUpperCase();
        } else if (m.group("kn") != null) {
            return "K";
        } else if (m.group("mmn") != null) {
            return "MM";
        } else if (m.group("seg") != null) {
            return "SEG";
        } else if (m.group("cr") != null) {
            return "CR";
        } else if (m.group("dr") != null) {
            return "DR";
        } else if (m.group("tmmn") != null) {
            return "TMM";
        }
        return "ST";
    }

    private static Map<String, String> families() {
        Map<String, String> families = new HashMap<>();
        for (String r : new String[] {"a", "b", "c", "d"}) {
            for (String name : new String[] {"r" + r + "x", "e" + r + "x", r + "x", r + "l", r + "h"}) {
                families.put(name, r);
            }
        }
        for (String r : new String[] {"si", "di", "bp", "sp"}) {
            for (String name : new String[] {"r" + r, "e" + r, r, r + "l"}) {
                families.put(name, r);
            }
        }
        return families;
    }
}
