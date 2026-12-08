import instructive.analyse.InstructionShapes;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.GZIPOutputStream;

/**
 * Builds analyse's cost tables from mca.py's output, one gzipped file per distinct
 * scheduling model, keyed by instruction shape (see {@code InstructionShapes}).
 *
 *     java -cp analyse/build/classes/java/main BuildTables.java OUT_DIR MCA_OUTPUT...
 *
 * Each MCA_OUTPUT is named ARCH-CPU.tsv. Texts are grouped by generic shape, whose cost
 * is the group's most common one (ties: the higher latency, then reciprocal throughput);
 * a specific shape is kept only where its own most common cost differs. CPUs whose
 * tables come out identical (LLVM gives several CPUs one model) share a file, named
 * after the first CPU given, and OUT_DIR/cpus.tsv maps every CPU to its file.
 */
public class BuildTables {

    public static void main(String[] args) throws IOException {
        Path out = Path.of(args[0]);
        Files.createDirectories(out);
        Map<String, String> tableOfContent = new LinkedHashMap<>();
        StringBuilder cpus = new StringBuilder("# LLVM CPU name, architecture, table (CPUs sharing a scheduling model "
                + "share a table)\n");
        for (int i = 1; i < args.length; i++) {
            Path input = Path.of(args[i]);
            String name = input.getFileName().toString().replaceFirst("\\.tsv$", "");
            String arch = name.substring(0, name.indexOf('-'));
            String cpu = name.substring(arch.length() + 1);
            InstructionShapes shapes = InstructionShapes.forArchitecture(arch).orElseThrow();
            List<String> lines = Files.readAllLines(input, StandardCharsets.UTF_8);
            String header = lines.get(0);
            String body = build(shapes, lines.subList(1, lines.size()));
            String content = header.replaceFirst("^# cpu \\S+ ", "# ") + "\n" + body;
            String table = tableOfContent.computeIfAbsent(content, c -> {
                writeGzip(out.resolve(cpu + ".tsv.gz"), "# scheduling model of LLVM CPU " + cpu + ": "
                        + c.substring(2));
                return cpu;
            });
            cpus.append(cpu).append('\t').append(arch).append('\t').append(table).append('\n');
            System.err.printf("%s: %s%n", cpu, table.equals(cpu) ? "new table" : "same as " + table);
        }
        write(out.resolve("cpus.tsv"), cpus.toString());
    }

    private static String build(InstructionShapes shapes, List<String> lines) {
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
        StringBuilder body = new StringBuilder();
        genericCost.forEach((shape, cost) -> body.append("g\t").append(shape).append('\t').append(cost).append('\n'));
        specificCost.forEach((shape, cost) -> body.append("s\t").append(shape).append('\t').append(cost).append('\n'));
        return body.toString();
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

    // Without a timestamp, so the same tables give the same bytes.
    private static void writeGzip(Path path, String content) {
        try (OutputStream file = Files.newOutputStream(path); GZIPOutputStream gzip = new GZIPOutputStream(file)) {
            gzip.write(content.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void write(Path path, String content) {
        try {
            Files.writeString(path, content, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
