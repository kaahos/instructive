import instructive.analyse.InstructionCosts;
import instructive.analyse.InstructionShapes;
import instructive.analyse.ilx.DecodeTree;
import instructive.analyse.ilx.LatencyIndexWriter;
import instructive.analyse.ilx.X86Key;
import instructive.disassemble.Instruction;
import instructive.disassemble.aarch64.Aarch64Disassembler;
import instructive.disassemble.x86.X86Disassembler;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Builds analyse's cost tables from mca.py's output: one ILX file per architecture
 * ({@code analyse/ILX.md}), {@code aarch64.ilx} and {@code x86_64.ilx}, whose forms are
 * instruction shapes (see {@code InstructionShapes}) found by a decode tree over the
 * instruction's encoding. Why a tree, and why these layouts: {@code analyse/FORM-LOOKUP.md}.
 *
 *     java -cp analyse/build/classes/java/main:disassemble/build/classes/java/main:disassemble/build/resources/main \
 *         BuildTables.java OUT_DIR MCA_OUTPUT...
 *
 * Each MCA_OUTPUT is named ARCH-CPU.tsv. Texts are grouped by generic shape, whose cost
 * is the group's most common one (ties: the higher latency, then reciprocal throughput);
 * a specific shape is kept only where its own most common cost differs. CPUs whose
 * tables come out identical (LLVM gives several CPUs one model) share a model, named
 * after the first CPU given. LLVM_VERSION, if set, goes into the files' provenance.
 *
 * AArch64 (ILX.md §8.6): every one of the 2^32 words is decoded with disassemble's
 * Aarch64Disassembler, and its form is its specific shape's if that is a form, else its
 * generic shape's, else UNKNOWN (a word that doesn't decode is a don't-care). That takes
 * TREE_THREADS threads (default 4) about 25 minutes.
 *
 * x86-64 (§8.7): over the 2^32 canonical keys of §3.2 instead: each key is encoded back to
 * bytes (X86Key.encode) with several register assignments, decoded, and kept if the bytes give
 * that key back. A key gets the form of its assignments with no registers equal, plus, where
 * an assignment with equal registers has a form of its own (zeroing idioms), the predicate
 * (§4.4) that best separates them, whose alternate (ALTF) is the generic form's specific form
 * with repeated registers. The ModRM-presence bitmap (MRMP) is found by decoding each opcode
 * with a memory and a register ModRM. About 10 minutes.
 *
 * AARCH64_TREE and X86_TREE give the node layout: a field width (1 to 8) for runs nodes, with
 * d for dense nodes. The defaults, 8 (byte-wide runs) and 4d (nibble-wide dense), are the
 * choices FORM-LOOKUP.md explains.
 */
public class BuildTables {

    // A CPU's table: the header's dispatch width and units, and its generic and specific costs.
    private record Table(int dispatch, List<String> units, Map<String, String> generic, Map<String, String> specific,
            Map<String, String> genericOf) {}

    public static void main(String[] args) throws IOException {
        Path out = Path.of(args[0]);
        Files.createDirectories(out);
        Map<String, Map<String, Table>> models = new LinkedHashMap<>();     // arch -> model -> table
        Map<String, Map<String, String>> cpus = new LinkedHashMap<>();      // arch -> cpu -> model
        for (int i = 1; i < args.length; i++) {
            Path input = Path.of(args[i]);
            String name = input.getFileName().toString().replaceFirst("\\.tsv$", "");
            String arch = name.substring(0, name.indexOf('-'));
            String cpu = name.substring(arch.length() + 1);
            InstructionShapes shapes = InstructionShapes.forArchitecture(arch).orElseThrow();
            List<String> lines = Files.readAllLines(input, StandardCharsets.UTF_8);
            Table table = build(lines.get(0), shapes, lines.subList(1, lines.size()));
            Map<String, Table> archModels = models.computeIfAbsent(arch, a -> new LinkedHashMap<>());
            String model = archModels.entrySet().stream().filter(e -> e.getValue().equals(table))
                    .map(Map.Entry::getKey).findFirst().orElse(cpu);
            archModels.putIfAbsent(model, table);
            cpus.computeIfAbsent(arch, a -> new LinkedHashMap<>()).put(cpu, model);
            System.err.printf("%s: %s%n", cpu, model.equals(cpu) ? "new model" : "same as " + model);
        }
        String llvm = System.getenv().getOrDefault("LLVM_VERSION", "unknown");
        for (String arch : models.keySet()) {
            LatencyIndexWriter writer = new LatencyIndexWriter(arch);
            Map<String, Integer> ids = new HashMap<>();
            models.get(arch).forEach((model, table) -> ids.put(model, writer.model(model,
                    "LLVM scheduling model of " + model, vendor(model), table.dispatch(), table.units())));
            cpus.get(arch).forEach((cpu, model) -> writer.cpu(cpu, ids.get(model)));
            models.get(arch).forEach((model, table) -> {
                int id = ids.get(model);
                table.generic().forEach((shape, cost) -> writer.generic(shape, id, cost(cost, table.units())));
                table.specific().forEach((shape, cost) -> writer.specific(shape, table.genericOf().get(shape), id,
                        cost(cost, table.units())));
            });
            writer.provenance(provenance(llvm));
            boolean aarch64 = arch.equals("aarch64");
            String spec = System.getenv().getOrDefault(aarch64 ? "AARCH64_TREE" : "X86_TREE", aarch64 ? "8" : "4d");
            int width = Integer.parseInt(spec.replaceFirst("d$", ""));
            DecodeTree tree = aarch64 ? aarch64Tree(writer, width) : x86Tree(writer, width, models.get(arch).values());
            writer.tree(tree, spec.endsWith("d") ? LatencyIndexWriter.Nodes.DENSE : LatencyIndexWriter.Nodes.RUNS);
            Files.write(out.resolve(arch + ".ilx"), writer.toBytes());
        }
    }

    private static String provenance(String llvm) {
        return "{\"source\":\"llvm-mca --instruction-tables=full\",\"llvm\":\"" + llvm
                + "\",\"generator\":\"analyse/tools/costs/BuildTables.java\"}";
    }

    // The tree of the 2^32 words, with fields of `width` bits.
    private static DecodeTree aarch64Tree(LatencyIndexWriter writer, int width) {
        Map<String, Integer> specific = writer.formIds(true);
        Map<String, Integer> generic = writer.formIds(false);
        InstructionShapes shapes = InstructionShapes.forArchitecture("aarch64").orElseThrow();
        ThreadLocal<Aarch64Disassembler> decoders = ThreadLocal.withInitial(Aarch64Disassembler::new);
        int threads = Integer.parseInt(System.getenv().getOrDefault("TREE_THREADS", "4"));
        long start = System.nanoTime();
        DecodeTree tree = DecodeTree.build(word -> {
            Instruction instruction = decoders.get().decode(word, 0x1000);
            if (!instruction.isDecoded()) {
                return DecodeTree.DONT_CARE;  // InstructionCosts doesn't look these up
            }
            Integer form = specific.get(shapes.specific(instruction.text()));
            if (form == null) {
                form = generic.get(shapes.generic(instruction.text()));
            }
            return form == null ? 0 : form;
        }, DecodeTree.uniform(32, width), threads);
        System.err.printf("aarch64 decode tree, %d-bit fields: %d nodes, %d bytes dense, depth %d; %.0f s on %d threads%n",
                width, tree.nodeCount(), tree.byteSize(), tree.depth(), (System.nanoTime() - start) / 1e9, threads);
        return tree;
    }

    // The tree of the canonical keys, with fields of `width` bits; sets the writer's MRMP and
    // alternates.
    private static DecodeTree x86Tree(LatencyIndexWriter writer, int width, java.util.Collection<Table> tables) {
        Map<String, Integer> specific = writer.formIds(true);
        Map<String, Integer> generic = writer.formIds(false);
        // A generic form's alternate: its specific form with repeated registers and nothing
        // else specific, the most repeats first (vpxor's all-equal zeroing idiom), then name.
        Map<Integer, String> alternateNames = new TreeMap<>();
        for (Table table : tables) {
            table.genericOf().forEach((shape, of) -> {
                if (shape.contains("'") && shape.replaceAll("'\\d", "").equals(of)) {
                    alternateNames.merge(generic.get(of), shape, (a, b) -> {
                        int order = Long.compare(b.chars().filter(c -> c == '\'').count(),
                                a.chars().filter(c -> c == '\'').count());
                        return order < 0 || order == 0 && a.compareTo(b) <= 0 ? a : b;
                    });
                }
            });
        }
        Map<Integer, Integer> alternates = new HashMap<>();
        alternateNames.forEach((form, shape) -> alternates.put(form, specific.get(shape)));
        // A specific form named as its generic is one LLVM costs apart where no register
        // repeats: the generic is its alternate.
        specific.forEach((shape, form) -> {
            if (generic.containsKey(shape)) {
                alternates.put(form, generic.get(shape));
            }
        });
        writer.alternates(alternates);
        System.err.printf("x86 alternates: %d%n", alternates.size());
        byte[] mrmp = modRmPresence();
        writer.modRmPresence(mrmp);
        InstructionShapes shapes = InstructionShapes.forArchitecture("x86_64").orElseThrow();
        ThreadLocal<X86Disassembler> decoders = ThreadLocal.withInitial(X86Disassembler::new);
        int threads = Integer.parseInt(System.getenv().getOrDefault("TREE_THREADS", "4"));
        long start = System.nanoTime();
        AtomicLong keys = new AtomicLong();
        AtomicLong predicated = new AtomicLong();
        AtomicLong imperfect = new AtomicLong();
        DecodeTree tree = DecodeTree.build(key -> {
            int form = x86Form(key, decoders.get(), shapes, specific, generic, alternates, mrmp, predicated, imperfect);
            if (form != DecodeTree.DONT_CARE) {
                keys.incrementAndGet();
            }
            return form;
        }, DecodeTree.uniform(32, width), threads);
        System.err.printf("x86 decode tree, %d-bit fields: %d nodes, %d bytes dense, depth %d; %d keys, %d with a predicate,"
                + " %d not separated exactly; %.0f s on %d threads%n", width, tree.nodeCount(), tree.byteSize(), tree.depth(),
                keys.get(), predicated.get(), imperfect.get(), (System.nanoTime() - start) / 1e9, threads);
        return tree;
    }

    // A key's leaf: form | predicate << 16, or DONT_CARE if no assignment of registers gives
    // bytes that decode back to it.
    static int x86Form(int key, X86Disassembler decoder, InstructionShapes shapes, Map<String, Integer> specific,
            Map<String, Integer> generic, Map<Integer, Integer> alternates, byte[] mrmp, AtomicLong predicated,
            AtomicLong imperfect) {
        int reg = key >>> 22 & 7;
        int rm = key >>> 25 & 7;
        boolean vex = (key >>> 11 & 3) != 0;
        boolean regForm = X86Key.regForm(key);
        // Probe first: most keys aren't instructions. Low registers too: mask registers are 0-7.
        long[] probe = new long[2];
        int other = reg != 5 && rm != 5 ? 5 : reg != 3 && rm != 3 ? 3 : 6;
        boolean decodes = false;
        for (int[] tuple : vex ? new int[][] {{reg, rm | 8, 0}, {reg, rm, 0}, {reg, rm | 8, other}, {reg, rm, other}}
                : new int[][] {{reg, rm | 8, 0}, {reg, rm, 0}}) {
            if (!decodes && x86Decode(key, tuple[0], tuple[1], tuple[2], decoder, shapes, specific, generic, mrmp, probe) >= 0) {
                decodes = true;
            }
        }
        if (!decodes) {
            return DecodeTree.DONT_CARE;
        }
        int[] regs = {reg, reg | 8};
        int[] rms = regForm ? new int[] {rm, rm | 8} : new int[] {rm};
        int[] vvvvs = vex ? new int[] {0, 3, 5, 13, reg, reg | 8, rm, rm | 8} : new int[] {0};
        List<long[]> found = new ArrayList<>();   // {canonical, form}
        java.util.Set<Long> seen = new java.util.HashSet<>();
        for (int r : regs) {
            for (int m : rms) {
                for (int v : vvvvs) {
                    long[] result = new long[2];
                    if (x86Decode(key, r, m, v, decoder, shapes, specific, generic, mrmp, result) >= 0
                            && seen.add(result[0])) {
                        found.add(result);
                    }
                }
            }
        }
        if (found.isEmpty()) {
            return DecodeTree.DONT_CARE;
        }
        // The base form: most common where no predicate holds (else anywhere), ties to the lower.
        Map<Integer, Integer> plain = new TreeMap<>();
        Map<Integer, Integer> all = new TreeMap<>();
        for (long[] f : found) {
            all.merge((int) f[1], 1, Integer::sum);
            boolean any = false;
            for (int p = 1; p <= X86Key.PREDICATES; p++) {
                any |= X86Key.predicate(p, f[0]);
            }
            if (!any) {
                plain.merge((int) f[1], 1, Integer::sum);
            }
        }
        Map<Integer, Integer> counts = plain.isEmpty() ? all : plain;
        int base = counts.entrySet().stream().max(Map.Entry.<Integer, Integer>comparingByValue()
                .thenComparing(Map.Entry.comparingByKey(Comparator.reverseOrder()))).orElseThrow().getKey();
        Integer alternate = alternates.get(base);
        int bestPredicate = 0;
        int bestScore = score(found, base, 0, alternates);
        if (alternate != null) {
            for (int p = 1; p <= X86Key.PREDICATES; p++) {
                int score = score(found, base, p, alternates);
                if (score > bestScore) {
                    bestScore = score;
                    bestPredicate = p;
                }
            }
        }
        if (bestPredicate != 0) {
            predicated.incrementAndGet();
        }
        if (bestScore < found.size()) {
            imperfect.incrementAndGet();
        }
        return base | bestPredicate << 16;
    }

    private static int score(List<long[]> found, int base, int predicate, Map<Integer, Integer> alternates) {
        int score = 0;
        for (long[] f : found) {
            int form = base;
            if (predicate != 0 && X86Key.predicate(predicate, f[0])) {
                form = alternates.get(base);
                if (predicate == 6 && X86Key.predicate(4, f[0]) && alternates.containsKey(form)) {
                    form = alternates.get(form);
                }
            }
            score += form == f[1] ? 1 : 0;
        }
        return score;
    }

    // Encodes a key with registers, decodes it and, if the instruction has the key, puts its
    // canonical form and form in result and returns the form; else -1.
    private static int x86Decode(int key, int reg, int rm, int vvvv, X86Disassembler decoder, InstructionShapes shapes,
            Map<String, Integer> specific, Map<String, Integer> generic, byte[] mrmp, long[] result) {
        // Immediates of 0x10, else 0, 1 or 0xff if that has no form: a comparison's predicate
        // is part of its mnemonic, vcmpeq_osps with 0x10 and vcmpeqps with 0 (vcmpbf16 is
        // costed only for predicates LLVM prints as numbers).
        int found = -1;
        for (int immediate : new int[] {0x10, 0x00, 0x01, 0xff}) {
            byte[] bytes = X86Key.encode(key, reg, rm, vvvv, mrmp, immediate);
            if (bytes == null) {
                return -1;
            }
            Instruction instruction = decoder.decode(bytes, 0, 0x1000);
            if (!instruction.isDecoded()) {
                return found;
            }
            long canonical = X86Key.canonicalise(instruction.encodingLow(), instruction.encodingHigh(),
                    instruction.length(), mrmp);
            if (canonical == X86Key.UNKNOWN || X86Key.key(canonical) != key) {
                return found;
            }
            String text = instruction.text();
            Integer form = specific.get(shapes.specific(text));
            if (form == null) {
                form = generic.get(shapes.generic(text));
            }
            result[0] = canonical;
            result[1] = form == null ? 0 : form;
            found = (int) result[1];
            if (found != 0) {
                break;
            }
        }
        return found;
    }

    // MRMP (ILX §6.6): an opcode has a ModRM byte if, for some reg field and prefixes, its
    // memory form (mod 0, rm 5: [rip + disp32]) and register form (mod 3) differ in whether
    // they decode or in length. Without one the byte after the opcode is an immediate or the
    // next instruction, whose value changes neither.
    static byte[] modRmPresence() {
        X86Disassembler decoder = new X86Disassembler();
        byte[] mrmp = new byte[X86Key.MRMP_SIZE];
        for (int encodingClass = 0; encodingClass < 3; encodingClass++) {
            for (int map = 0; map < 8; map++) {
                List<byte[]> prefixes = prefixes(encodingClass, map);
                for (int opcode = 0; opcode < 256 && !prefixes.isEmpty(); opcode++) {
                    if (encodingClass == 0 && (map == 0 && (opcode == 0x0F || opcode == 0xC4 || opcode == 0xC5
                            || opcode == 0x62 || (opcode & 0xF0) == 0x40 || legacyPrefix(opcode))
                            || map == 1 && (opcode == 0x0F || opcode == 0x38 || opcode == 0x3A))) {
                        continue;
                    }
                    boolean modrm = false;
                    for (int p = 0; p < prefixes.size() && !modrm; p++) {
                        for (int reg = 0; reg < 8 && !modrm; reg++) {
                            Instruction register = decoder.decode(bytes(prefixes.get(p), opcode, 0xC0 | reg << 3), 0, 0);
                            // [rip + disp32], and [rbx + 8*rcx + disp8] for what needs a SIB (AMX).
                            for (int memoryModRm : new int[] {0x05, 0x44}) {
                                Instruction memory = decoder.decode(bytes(prefixes.get(p), opcode, memoryModRm | reg << 3), 0, 0);
                                modrm |= memory.isDecoded() != register.isDecoded()
                                        || memory.isDecoded() && memory.length() != register.length();
                            }
                        }
                    }
                    if (modrm) {
                        int bit = (encodingClass * 8 + map) * 256 + opcode;
                        mrmp[bit >>> 3] |= (byte) (1 << (bit & 7));
                    }
                }
            }
        }
        return mrmp;
    }

    private static boolean legacyPrefix(int b) {
        return b == 0xF0 || b == 0xF2 || b == 0xF3 || b == 0x66 || b == 0x67
                || b == 0x2E || b == 0x36 || b == 0x3E || b == 0x26 || b == 0x64 || b == 0x65;
    }

    private static byte[] bytes(byte[] prefix, int opcode, int modrm) {
        byte[] bytes = Arrays.copyOf(prefix, prefix.length + 14);
        bytes[prefix.length] = (byte) opcode;
        bytes[prefix.length + 1] = (byte) modrm;
        Arrays.fill(bytes, prefix.length + 2, bytes.length, (byte) 0x10);
        if ((modrm & 0xC7) == 0x44) {
            bytes[prefix.length + 2] = (byte) 0xCB;  // SIB: 8 * rcx + rbx
        }
        return bytes;
    }

    // Prefix and escape bytes reaching each opcode of a class and map, with every W, L and pp.
    private static List<byte[]> prefixes(int encodingClass, int map) {
        List<byte[]> prefixes = new ArrayList<>();
        if (encodingClass == 0) {
            if (map > 3) {
                return prefixes;
            }
            byte[] escape = map == 0 ? new byte[0] : map == 1 ? new byte[] {0x0F}
                    : new byte[] {0x0F, (byte) (map == 2 ? 0x38 : 0x3A)};
            for (int[] legacy : new int[][] {{}, {0x66}, {0xF3}, {0xF2}, {0x48}, {0x66, 0x48}, {0xF3, 0x48},
                    {0xF2, 0x48}}) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                for (int b : legacy) {
                    out.write(b);
                }
                out.write(escape, 0, escape.length);
                prefixes.add(out.toByteArray());
            }
        } else if (encodingClass == 1) {
            if (map < 1 || map > 3) {
                return prefixes;
            }
            for (int w = 0; w < 2; w++) {
                for (int l = 0; l < 2; l++) {
                    for (int pp = 0; pp < 4; pp++) {
                        prefixes.add(new byte[] {(byte) 0xC4, (byte) (0xE0 | map), (byte) (w << 7 | 0x78 | l << 2 | pp)});
                    }
                }
            }
        } else {
            if (map != 1 && map != 2 && map != 3 && map != 5 && map != 6) {
                return prefixes;
            }
            for (int w = 0; w < 2; w++) {
                for (int l = 0; l < 3; l++) {
                    for (int pp = 0; pp < 4; pp++) {
                        prefixes.add(new byte[] {0x62, (byte) (0xF0 | map), (byte) (w << 7 | 0x7C | pp),
                                (byte) (l << 5 | 0x08)});
                    }
                }
            }
        }
        return prefixes;
    }

    // ILX vendor codes (ILX.md, MODL).
    private static int vendor(String model) {
        if (model.startsWith("apple")) {
            return 4;
        } else if (model.startsWith("ampere")) {
            return 5;
        } else if (model.startsWith("thunderx")) {
            return 6;
        } else if (model.equals("a64fx")) {
            return 7;
        } else if (model.equals("tsv110")) {
            return 8;
        } else if (model.startsWith("cortex") || model.startsWith("neoverse")) {
            return 3;
        } else if (model.startsWith("znver")) {
            return 2;
        } else if (model.equals("x86-64")) {
            return 0;
        }
        return 1;
    }

    // uops, latency, reciprocal throughput, flags, unit=cycles,... (units by index).
    private static InstructionCosts.Cost cost(String columns, List<String> units) {
        String[] fields = columns.split("\t", -1);
        Map<String, Double> pressure = new LinkedHashMap<>();
        if (!fields[4].isEmpty()) {
            for (String use : fields[4].split(",")) {
                int eq = use.indexOf('=');
                pressure.put(units.get(Integer.parseInt(use.substring(0, eq))), Double.parseDouble(use.substring(eq + 1)));
            }
        }
        return new InstructionCosts.Cost(Integer.parseInt(fields[0]), Integer.parseInt(fields[1]),
                Double.parseDouble(fields[2]), fields[3].contains("l"), fields[3].contains("s"), pressure);
    }

    // The header: "# cpu NAME dispatch N units A,B,...".
    private static Table build(String header, InstructionShapes shapes, List<String> lines) {
        String[] words = header.split(" ");
        int dispatch = Integer.parseInt(words[4]);
        List<String> units = words.length > 6 ? Arrays.asList(words[6].split(",")) : List.of();
        Map<String, Map<String, Integer>> generic = new HashMap<>();
        Map<String, Map<String, Integer>> specific = new HashMap<>();
        Map<String, String> genericOf = new HashMap<>();
        for (String line : lines) {
            int tab = line.indexOf('\t');
            String text = line.substring(0, tab);
            String cost = line.substring(tab + 1);
            if (cost.split("\t")[1].equals("4294967295")) {
                // llvm-mca's unknown latency (-1 unsigned): Apple's model on system
                // instructions.
                continue;
            }
            String g = shapes.generic(text);
            String s = shapes.specific(text);
            generic.computeIfAbsent(g, k -> new HashMap<>()).merge(cost, 1, Integer::sum);
            specific.computeIfAbsent(s, k -> new HashMap<>()).merge(cost, 1, Integer::sum);
            String previous = genericOf.putIfAbsent(s, g);
            if (previous != null && !previous.equals(g)) {
                throw new IllegalStateException(s + " has two generic shapes: " + previous + ", " + g);
            }
        }
        Map<String, String> genericCost = new TreeMap<>();
        generic.forEach((shape, costs) -> genericCost.put(shape, mode(costs)));
        Map<String, String> specificCost = new TreeMap<>();
        specific.forEach((shape, costs) -> {
            String cost = mode(costs);
            if (!cost.equals(genericCost.get(genericOf.get(shape)))) {
                specificCost.put(shape, cost);
            }
        });
        genericOf.keySet().retainAll(specificCost.keySet());
        return new Table(dispatch, List.copyOf(units), genericCost, specificCost, new TreeMap<>(genericOf));
    }

    // Columns: uops, latency, reciprocal throughput, flags, pressure.
    private static String mode(Map<String, Integer> costs) {
        return costs.entrySet().stream()
                .max(Comparator.<Map.Entry<String, Integer>>comparingInt(Map.Entry::getValue)
                        .thenComparingDouble(e -> column(e.getKey(), 1))
                        .thenComparingDouble(e -> column(e.getKey(), 2))
                        .thenComparing(Map.Entry::getKey, Comparator.reverseOrder()))
                .orElseThrow().getKey();
    }

    private static double column(String cost, int index) {
        return Double.parseDouble(cost.split("\t")[index]);
    }
}
