import instructive.disassemble.Instruction;
import instructive.disassemble.aarch64.Aarch64Disassembler;
import java.io.*;
import java.util.*;

/**
 * Compares Aarch64Disassembler with reference lines "hexaddress<TAB>hexword<TAB>text" (or
 * {@code <invalid>}). Prints, per encoding space (as common.space_of), how many valid words
 * are decoded to LLVM's text, decoded differently, or left undecoded, and how many words
 * LLVM rejects were decoded; then the mismatches and undecoded words by mnemonic, with
 * examples.
 *
 * <p>Usage: java -cp disassemble.jar RefCheck.java REFERENCE [EXAMPLES [TOP [AGREED]]], where
 * REFERENCE "-" is standard input and AGREED receives the lines both decoders agree on
 * (undecoded valid words excluded).
 */
public class RefCheck {
    static String space(int word) {
        int op0 = (word >>> 25) & 0xF;
        if (op0 == 0 && word < 0) return "sme";
        if (op0 == 0b0010) return "sve";
        if ((op0 & 0b0111) == 0b0111 || ((op0 & 0b0101) == 0b0100 && (word >>> 26 & 1) != 0)) return "fpsimd";
        return "scalar";
    }

    static final String[] SPACES = {"scalar", "fpsimd", "sve", "sme"};

    public static void main(String[] args) throws IOException {
        Aarch64Disassembler d = new Aarch64Disassembler();
        int perKey = args.length > 1 ? Integer.parseInt(args[1]) : 3;
        int top = args.length > 2 ? Integer.parseInt(args[2]) : 40;
        PrintWriter agree = args.length > 3 ? new PrintWriter(new FileWriter(args[3])) : null;
        Map<String, long[]> counts = new LinkedHashMap<>(); // matched, mismatched, undecoded, invalid, claimed
        for (String s : SPACES) counts.put(s, new long[5]);
        Map<String, Integer> bad = new HashMap<>();
        Map<String, Integer> undecoded = new HashMap<>();
        Map<String, List<String>> examples = new HashMap<>();
        try (BufferedReader in = new BufferedReader(args[0].equals("-") ? new InputStreamReader(System.in) : new FileReader(args[0]), 1 << 20)) {
            for (String line; (line = in.readLine()) != null; ) {
                String[] f = line.split("\t");
                if (f.length < 3) continue;
                long address = Long.parseUnsignedLong(f[0], 16);
                int word = Integer.parseUnsignedInt(f[1], 16);
                long[] c = counts.get(space(word));
                Instruction i;
                String got;
                try {
                    i = d.decode(word, address);
                    got = i.text();
                } catch (RuntimeException e) {
                    i = null;
                    got = "EXCEPTION " + e;
                }
                boolean decoded = i != null && i.isDecoded();
                if (f[2].equals("<invalid>")) {
                    c[3]++;
                    if (decoded) {
                        c[4]++;
                        note(bad, examples, perKey, "INVALID " + i.mnemonic(), f[1] + "\n      got:  " + got);
                    } else if (agree != null) {
                        agree.println(line);
                    }
                } else if (got.equals(f[2])) {
                    c[0]++;
                    if (agree != null) agree.println(line);
                } else if (!decoded && i != null) {
                    c[2]++;
                    note(undecoded, examples, perKey, space(word) + " " + f[2].split(" ")[0], f[1] + "  " + f[2] + "  [" + i.kind() + "]");
                } else {
                    c[1]++;
                    note(bad, examples, perKey, f[2].split(" ")[0], f[1] + " at " + f[0] + "\n      want: " + f[2] + "\n      got:  " + got);
                }
            }
        }
        if (agree != null) agree.close();
        System.out.printf("%-8s %10s %10s %10s %10s %10s%n", "space", "matched", "mismatched", "undecoded", "invalid", "claimed");
        counts.forEach((s, c) -> {
            if (Arrays.stream(c).sum() > 0) System.out.printf("%-8s %10d %10d %10d %10d %10d%n", s, c[0], c[1], c[2], c[3], c[4]);
        });
        print("Mismatches and invalid words decoded", bad, examples, top);
        print("Valid words left undecoded", undecoded, examples, top);
    }

    static void note(Map<String, Integer> counts, Map<String, List<String>> examples, int perKey, String key, String example) {
        counts.merge(key, 1, Integer::sum);
        List<String> ex = examples.computeIfAbsent(key, k -> new ArrayList<>());
        if (ex.size() < perKey) ex.add(example);
    }

    static void print(String title, Map<String, Integer> counts, Map<String, List<String>> examples, int top) {
        if (counts.isEmpty()) return;
        System.out.println();
        System.out.println(title + ": " + counts.values().stream().mapToInt(Integer::intValue).sum() + " words, " + counts.size() + " mnemonics");
        counts.entrySet().stream().sorted((a, b) -> b.getValue() - a.getValue()).limit(top).forEach(e -> {
            System.out.println(e.getValue() + "\t" + e.getKey());
            examples.get(e.getKey()).forEach(x -> System.out.println("    " + x));
        });
    }
}
