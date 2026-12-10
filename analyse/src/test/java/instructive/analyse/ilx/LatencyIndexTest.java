package instructive.analyse.ilx;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import instructive.analyse.InstructionCosts;
import instructive.disassemble.Instruction;
import instructive.disassemble.aarch64.Aarch64Disassembler;
import instructive.disassemble.x86.X86Disassembler;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32C;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** The ILX format of {@code analyse/ILX.md}, on small files written here. */
class LatencyIndexTest {
    private static final List<String> UNITS = List.of("ALU", "DIV");

    private static InstructionCosts.Cost cost(int microOps, int latency, double throughput, Map<String, Double> pressure) {
        return new InstructionCosts.Cost(microOps, latency, throughput, false, false, pressure);
    }

    // The file, with a decode tree giving key k form k (the forms are what's tested here).
    static byte[] toBytes(LatencyIndexWriter writer) {
        int forms = writer.formIds(false).size() + writer.formIds(true).size() + 1;
        writer.tree(DecodeTree.build(key -> key < forms ? key : 0, 8, 1));
        writer.modRmPresence(new byte[X86Key.MRMP_SIZE]);
        return writer.toBytes();
    }

    // Two models; "sdiv W, W, W" only on the first; a zeroing idiom specific to the first.
    private static byte[] example(boolean reversed) {
        LatencyIndexWriter writer = new LatencyIndexWriter("aarch64");
        int fast = writer.model("fast", "a fast core", 3, 8, UNITS);
        int slow = writer.model("slow", "a slow core", 3, 2, UNITS);
        writer.cpu("fast-1", fast);
        writer.cpu("fast-2", fast);
        writer.cpu("slow-1", slow);
        Runnable[] puts = {
            () -> writer.generic("add W, W, W", fast, cost(1, 1, 0.25, Map.of("ALU", 0.25))),
            () -> writer.generic("add W, W, W", slow, cost(1, 2, 1.0 / 3, Map.of("ALU", 0.3333))),
            () -> writer.generic("sdiv W, W, W", fast, cost(1, 12, 10.33, Map.of("DIV", 10.33))),
            () -> writer.generic("udf #I", slow, cost(1, 1000, 1, Map.of())),
            () -> writer.specific("eor W'1, W'1, W'1", "eor W, W, W", fast, cost(1, 0, 0.125, Map.of())),
            () -> writer.generic("eor W, W, W", fast, cost(1, 1, 0.25, Map.of("ALU", 0.25))),
            () -> writer.generic("eor W, W, W", slow, cost(1, 1, 0.5, Map.of("ALU", 0.5))),
        };
        for (int i = 0; i < puts.length; i++) {
            puts[reversed ? puts.length - 1 - i : i].run();
        }
        writer.generic("ldr X, [X]", slow, new InstructionCosts.Cost(1, 4, 0.5, true, false, Map.of("ALU", 0.5)));
        writer.provenance("{\"source\":\"test\"}");
        return toBytes(writer);
    }

    @Test
    void readsWhatWasWritten() {
        LatencyIndex index = LatencyIndex.read(example(false));
        assertEquals("aarch64", index.architecture());
        assertEquals(2, index.modelCount());
        assertEquals(Map.of("fast-1", 0, "fast-2", 0, "slow-1", 1), index.cpus());
        assertEquals("slow", index.modelName(1));
        assertEquals("a slow core", index.modelDescription(1));
        assertEquals(3, index.vendor(1));
        assertEquals(8, index.dispatchWidth(0));
        assertEquals(UNITS, index.units(1));
        assertEquals(LatencyIndexWriter.PLANES.size(), index.planeCount());
        assertEquals(-1, index.planeId("REG_MAX"));

        int latency = index.planeId("LATENCY");
        int throughput = index.planeId("RTHROUGHPUT");
        int add = index.formNamed("add W, W, W");
        assertEquals("add W, W, W", index.formName(add));
        assertEquals(1, LatencyIndex.value(index.cell(add, 0, latency)));
        assertEquals(LatencyIndex.Kind.MODELLED, LatencyIndex.kind(index.cell(add, 0, latency)));
        assertEquals(40, index.cell(add, 1, throughput));
        assertEquals(LatencyIndexWriter.DENOMINATOR, index.denominator(throughput));

        // No cost on the slow model: an unknown cell, NONE elsewhere.
        int sdiv = index.formNamed("sdiv W, W, W");
        assertEquals(LatencyIndex.Kind.UNKNOWN, LatencyIndex.kind(index.cell(sdiv, 1, latency)));
        assertEquals(LatencyIndex.NONE, index.cell(sdiv, 1, throughput));
        // 10.33 is 31/3 printed to two decimals: stored as 1240/120.
        assertEquals(1240, index.cell(sdiv, 0, throughput));
        int pressure = index.cell(sdiv, 0, index.planeId("PRESSURE"));
        assertEquals(1, index.pressureLength(pressure));
        assertEquals("DIV", UNITS.get(index.pressureUnit(pressure, 0)));
        assertEquals(1240.0 / 120, index.pressureCycles(pressure, 0));

        // Latencies past 255 saturate.
        int udf = index.cell(index.formNamed("udf #I"), 1, latency);
        assertEquals(255, LatencyIndex.value(udf));
        assertTrue(LatencyIndex.saturated(udf));

        // A specific shape costs its generic shape's where it has no cost of its own.
        int idiom = index.formNamed("eor W'1, W'1, W'1");
        assertEquals(0, LatencyIndex.value(index.cell(idiom, 0, latency)));
        assertEquals(60, index.cell(idiom, 1, throughput));
        assertNotEquals(index.row(index.formNamed("eor W, W, W")), index.row(idiom));

        int ldr = index.formNamed("ldr X, [X]");
        assertEquals(1, index.cell(ldr, 1, index.planeId("FLAGS")));
        assertEquals(LatencyIndex.UNKNOWN_FORM, index.formNamed("add W'1, W'1, W'1"));
        assertEquals(LatencyIndex.UNKNOWN_FORM, index.formNamed("mul W, W, W"));
        assertEquals(LatencyIndex.Kind.UNKNOWN, LatencyIndex.kind(index.cell(LatencyIndex.UNKNOWN_FORM, 0, latency)));
    }

    // Forms that cost the same on every model share a row.
    // The example's costs, with forms found by a decode tree of the key's low 16 bits.
    private static byte[] withTree(DecodeTree[] built) {
        return withTree(built, LatencyIndexWriter.Nodes.RUNS);
    }

    private static byte[] withTree(DecodeTree[] built, LatencyIndexWriter.Nodes nodes) {
        LatencyIndexWriter writer = new LatencyIndexWriter("aarch64");
        int fast = writer.model("fast", "a fast core", 3, 8, UNITS);
        writer.cpu("fast-1", fast);
        writer.generic("add W, W, W", fast, cost(1, 1, 0.25, Map.of("ALU", 0.25)));
        writer.generic("sdiv W, W, W", fast, cost(1, 12, 10.33, Map.of("DIV", 10.33)));
        writer.specific("eor W'1, W'1, W'1", "eor W, W, W", fast, cost(1, 0, 0.125, Map.of()));
        writer.generic("eor W, W, W", fast, cost(1, 1, 0.25, Map.of("ALU", 0.25)));
        Map<String, Integer> generic = writer.formIds(false);
        Map<String, Integer> specific = writer.formIds(true);
        DecodeTree tree = DecodeTree.build(key -> switch (key >>> 12 & 0xF) {
            case 1 -> generic.get("add W, W, W");
            case 2 -> generic.get("sdiv W, W, W");
            case 3 -> (key & 0x1F) == (key >>> 5 & 0x1F) ? specific.get("eor W'1, W'1, W'1") : generic.get("eor W, W, W");
            default -> 0;
        }, 16, 2);
        writer.tree(tree, nodes);
        assertThrows(IllegalStateException.class,
                () -> writer.generic("udf #I", fast, cost(1, 1, 1, Map.of())));
        built[0] = tree;
        return writer.toBytes();
    }

    @ParameterizedTest
    @EnumSource(LatencyIndexWriter.Nodes.class)
    void findsFormsWithADecodeTree(LatencyIndexWriter.Nodes nodes) {
        DecodeTree[] tree = new DecodeTree[1];
        byte[] bytes = withTree(tree, nodes);
        LatencyIndex index = LatencyIndex.read(bytes);
        assertThrows(IllegalStateException.class, () -> index.formX86(0x90, 0, 1));
        for (int key = 0; key < 1 << 16; key++) {
            assertEquals(tree[0].lookup(key), index.formA64(key | 0x5A00_0000), Integer.toHexString(key));
        }
        int latency = index.planeId("LATENCY");
        assertEquals("sdiv W, W, W", index.formName(index.formA64(0x2000)));
        assertEquals(12, LatencyIndex.value(index.cell(index.formA64(0x2000), 0, latency)));
        assertEquals("eor W'1, W'1, W'1", index.formName(index.formA64(0x3021)));
        assertEquals(0, LatencyIndex.value(index.cell(index.formA64(0x3021), 0, latency)));
        assertEquals("eor W, W, W", index.formName(index.formA64(0x3022)));
        assertEquals(LatencyIndex.UNKNOWN_FORM, index.formA64(0x7000));
        assertArrayEquals(bytes, withTree(new DecodeTree[1], nodes));

        // From instructions: the DAG's form for words that decode, UNKNOWN for those that don't.
        Aarch64Disassembler decoder = new Aarch64Disassembler();
        java.util.Random random = new java.util.Random(3);
        int decoded = 0;
        for (int i = 0; i < 10_000; i++) {
            Instruction instruction = decoder.decode(random.nextInt(), 0x1000);
            if (instruction.isDecoded()) {
                decoded++;
                assertEquals(index.formA64(instruction.word()), index.form(instruction), instruction.toString());
            } else {
                assertEquals(LatencyIndex.UNKNOWN_FORM, index.form(instruction));
            }
        }
        assertTrue(decoded > 1000);
    }

    // An x86 file whose tree keys xor and add by opcode, xor with predicate 1 (reg == rm) for
    // its zeroing idiom.
    private static byte[] x86WithTree(LatencyIndexWriter.Nodes nodes, int predicate) {
        LatencyIndexWriter writer = new LatencyIndexWriter("x86_64");
        int fast = writer.model("fast", "a fast core", 1, 4, UNITS);
        writer.cpu("fast-1", fast);
        writer.generic("add R32, R32", fast, cost(1, 1, 0.25, Map.of("ALU", 0.25)));
        writer.generic("xor R32, R32", fast, cost(1, 1, 0.25, Map.of("ALU", 0.25)));
        writer.specific("xor R32'1, R32'1", "xor R32, R32", fast, cost(1, 0, 0.25, Map.of()));
        Map<String, Integer> generic = writer.formIds(false);
        int xor = generic.get("xor R32, R32");
        writer.alternates(Map.of(xor, writer.formIds(true).get("xor R32'1, R32'1")));
        writer.modRmPresence(X86KeyTest.mrmp(new int[][] {{0, 0, 0x01}, {0, 0, 0x31}}));
        DecodeTree tree = DecodeTree.build(key -> switch (key & 0xFF) {
            case 0x01 -> generic.get("add R32, R32");
            case 0x31 -> xor | predicate << 16;
            default -> 0;
        }, DecodeTree.uniform(16, 8), 2);  // the opcode is in the low 16 bits
        writer.tree(tree, nodes);
        return writer.toBytes();
    }

    @ParameterizedTest
    @EnumSource(LatencyIndexWriter.Nodes.class)
    void findsX86FormsWithADecodeTree(LatencyIndexWriter.Nodes nodes) {
        LatencyIndex index = LatencyIndex.read(x86WithTree(nodes, 1));
        java.util.function.Function<String, String> form = hex -> {
            byte[] bytes = java.util.HexFormat.of().parseHex(hex);
            long low = 0;
            for (int i = 0; i < bytes.length; i++) {
                low |= (bytes[i] & 0xFFL) << (8 * i);
            }
            int f = index.formX86(low, 0, bytes.length);
            return f == LatencyIndex.UNKNOWN_FORM ? "UNKNOWN" : index.formName(f);
        };
        assertEquals("xor R32'1, R32'1", form.apply("31c0"));    // xor eax, eax
        assertEquals("xor R32'1, R32'1", form.apply("4531c0"));  // xor r8d, r8d
        assertEquals("xor R32, R32", form.apply("31c8"));        // xor eax, ecx
        assertEquals("xor R32, R32", form.apply("4131c0"));      // xor r8d, eax
        assertEquals("add R32, R32", form.apply("01c8"));
        assertEquals("UNKNOWN", form.apply("0f05"));             // syscall: no form
        assertEquals("UNKNOWN", form.apply("31"));               // no ModRM: no key
        assertThrows(IllegalStateException.class, () -> index.formA64(0));

        // From decoded instructions.
        X86Disassembler decoder = new X86Disassembler();
        assertEquals("xor R32'1, R32'1",
                index.formName(index.form(decoder.decode(new byte[] {0x31, (byte) 0xc0}, 0, 0x1000))));
        // Predicates past 6 aren't defined for x86.
        assertThrows(IllegalArgumentException.class, () -> LatencyIndex.read(x86WithTree(nodes, 7)));
    }

    @ParameterizedTest
    @EnumSource(LatencyIndexWriter.Nodes.class)
    void rejectsDamagedTrees(LatencyIndexWriter.Nodes nodes) {
        byte[] good = withTree(new DecodeTree[1], nodes);
        ByteBuffer buffer = ByteBuffer.wrap(good).order(ByteOrder.LITTLE_ENDIAN);
        int root = buffer.getInt(24);
        int header = buffer.getInt(root);
        boolean runs = (header & LatencyIndex.RUNS) != 0;
        assertEquals(nodes == LatencyIndexWriter.Nodes.RUNS, runs);
        int count = runs ? ((header >>> LatencyIndex.RUN_COUNT_SHIFT) & 0xFF) + 1 : 16;
        int children = root + 4 + (runs ? (count + 3) & ~3 : 0);
        // A child pointing back at the root: a cycle.
        byte[] cyclic = good.clone();
        int internal = -1;
        for (int i = 0; i < count && internal < 0; i++) {
            if (buffer.getInt(children + 4 * i) >= 0) {
                internal = children + 4 * i;
            }
        }
        ByteBuffer.wrap(cyclic).order(ByteOrder.LITTLE_ENDIAN).putInt(internal < 0 ? children : internal, root);
        assertThrows(IllegalArgumentException.class, () -> LatencyIndex.read(recrc(cyclic)));
        // A leaf with a form past the end.
        byte[] badForm = good.clone();
        int leaf = -1;
        for (int i = 0; i < count && leaf < 0; i++) {
            if (buffer.getInt(children + 4 * i) < 0) {
                leaf = children + 4 * i;
            }
        }
        if (runs) {
            // Run starts out of order, or not from 0.
            assertTrue(count >= 2);
            byte[] unordered = good.clone();
            unordered[root + 5] = 0;
            assertThrows(IllegalArgumentException.class, () -> LatencyIndex.read(recrc(unordered)));
            byte[] late = good.clone();
            late[root + 4] = 1;
            assertThrows(IllegalArgumentException.class, () -> LatencyIndex.read(recrc(late)));
        }
        ByteBuffer.wrap(badForm).order(ByteOrder.LITTLE_ENDIAN).putInt(leaf, 0x8000_7FFF);
        assertThrows(IllegalArgumentException.class, () -> LatencyIndex.read(recrc(badForm)));
        // A predicate on a form with no alternate.
        byte[] badPredicate = good.clone();
        ByteBuffer.wrap(badPredicate).order(ByteOrder.LITTLE_ENDIAN).putInt(leaf, 0x8001_0001);
        assertThrows(IllegalArgumentException.class, () -> LatencyIndex.read(recrc(badPredicate)));
    }

    @Test
    void sharesRows() {
        LatencyIndexWriter writer = new LatencyIndexWriter("x86_64");
        int model = writer.model("m", "", 1, 4, UNITS);
        writer.generic("add R32, R32", model, cost(1, 1, 0.25, Map.of("ALU", 0.25)));
        writer.generic("sub R32, R32", model, cost(1, 1, 0.25, Map.of("ALU", 0.25)));
        writer.generic("imul R32, R32", model, cost(1, 3, 1, Map.of("ALU", 1.0)));
        LatencyIndex index = LatencyIndex.read(toBytes(writer));
        assertEquals("x86_64", index.architecture());
        assertEquals(3, index.rowCount());
        assertEquals(index.row(index.formNamed("add R32, R32")), index.row(index.formNamed("sub R32, R32")));
    }

    @Test
    void isDeterministic() {
        assertArrayEquals(example(false), example(true));
    }

    // Fractions are rounded to 1/120ths; what doesn't fit in a cell is refused.
    @Test
    void roundsFractionsAndRefusesWhatDoesntFit() {
        LatencyIndexWriter writer = new LatencyIndexWriter("aarch64");
        int model = writer.model("m", "", 3, 4, UNITS);
        writer.generic("add W, W, W", model, cost(1, 1, 0.1234, Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> writer.generic("add W, W, W", model, cost(1, 1, 0.25, Map.of("MUL", 1.0))));
        LatencyIndex index = LatencyIndex.read(toBytes(writer));
        assertEquals(15, index.cell(index.formNamed("add W, W, W"), model, index.planeId("RTHROUGHPUT")));
        LatencyIndexWriter tooSlow = new LatencyIndexWriter("aarch64");
        tooSlow.model("m", "", 3, 4, UNITS);
        tooSlow.generic("sdiv W, W, W", 0, cost(1, 1, 600, Map.of()));
        assertThrows(IllegalArgumentException.class, () -> toBytes(tooSlow));
    }

    @Test
    void rejectsDamagedFiles() {
        byte[] file = example(false);
        byte[] magic = file.clone();
        magic[0] = 'X';
        assertThrows(IllegalArgumentException.class, () -> LatencyIndex.read(magic));
        byte[] major = file.clone();
        major[4] = 2;
        assertThrows(IllegalArgumentException.class, () -> LatencyIndex.read(major));
        byte[] flipped = file.clone();
        flipped[flipped.length - 100] ^= 1;
        assertThrows(IllegalArgumentException.class, () -> LatencyIndex.read(flipped));
        byte[] truncated = java.util.Arrays.copyOf(file, file.length - 64);
        assertThrows(IllegalArgumentException.class, () -> LatencyIndex.read(truncated));
    }

    // A minor version may add sections; readers ignore tags they don't know.
    @Test
    void ignoresUnknownSections() {
        byte[] file = example(false);
        ByteBuffer buffer = ByteBuffer.wrap(file).order(ByteOrder.LITTLE_ENDIAN);
        int sections = buffer.getShort(10);
        for (int i = 0; i < sections; i++) {
            int entry = LatencyIndex.HEADER_SIZE + i * LatencyIndex.DIRECTORY_ENTRY_SIZE;
            if (LatencyIndex.tag(buffer.getInt(entry)).equals("PROV")) {
                buffer.putInt(entry, LatencyIndex.tag("XTRA"));
            }
        }
        CRC32C crc = new CRC32C();
        crc.update(file, LatencyIndex.HEADER_SIZE, file.length - LatencyIndex.HEADER_SIZE);
        buffer.putInt(40, (int) crc.getValue());
        assertEquals(2, LatencyIndex.read(file).modelCount());
    }

    // The file with its CRC recomputed, so only the damage is wrong.
    private static byte[] recrc(byte[] file) {
        CRC32C crc = new CRC32C();
        crc.update(file, LatencyIndex.HEADER_SIZE, file.length - LatencyIndex.HEADER_SIZE);
        ByteBuffer.wrap(file).order(ByteOrder.LITTLE_ENDIAN).putInt(40, (int) crc.getValue());
        return file;
    }
}
