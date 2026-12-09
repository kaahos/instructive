package instructive.analyse.ilx;

import instructive.analyse.InstructionCosts;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.zip.CRC32C;

/**
 * Writes an ILX file (see {@code analyse/ILX.md}) of instruction costs, one architecture per
 * file. Forms are the shapes given, generic and specific, named by them; a specific shape
 * with no cost of its own on a model costs what its generic shape does there. A decode tree
 * ({@link #tree}) maps instructions' encodings to forms, built once every cost is in, with
 * {@link #formIds}.
 *
 * <p>The same calls, in any order of shapes, give the same bytes.
 */
public final class LatencyIndexWriter {
    /** The planes written, in order. */
    public static final List<String> PLANES = List.of("LATENCY", "RTHROUGHPUT", "UOPS", "FLAGS", "PRESSURE");
    /**
     * Fractions of a cycle are stored in 1/120ths, rounded: halves, thirds, quarters, fifths,
     * sixths and eighths exactly.
     */
    public static final int DENOMINATOR = 120;
    static final int FLAG_MAY_LOAD = 1;
    static final int FLAG_MAY_STORE = 2;

    private record Model(String name, String description, int vendor, int dispatchWidth, List<String> units) {}

    private record Shape(boolean specific, String name) implements Comparable<Shape> {
        @Override
        public int compareTo(Shape other) {
            int order = Boolean.compare(specific, other.specific);
            return order != 0 ? order : Arrays.compareUnsigned(name.getBytes(StandardCharsets.UTF_8),
                    other.name.getBytes(StandardCharsets.UTF_8));
        }
    }

    private final String architecture;
    private final List<Model> models = new ArrayList<>();
    private final Map<String, Integer> cpus = new LinkedHashMap<>();
    private final Map<Shape, Map<Integer, InstructionCosts.Cost>> costs = new TreeMap<>();
    private final Map<String, String> genericOf = new HashMap<>();
    private String provenance;
    private DecodeTree tree;

    public LatencyIndexWriter(String architecture) {
        if (!architecture.equals("x86_64") && !architecture.equals("aarch64")) {
            throw new IllegalArgumentException("architecture " + architecture);
        }
        this.architecture = architecture;
    }

    /** Adds a model, returning its ID. */
    public int model(String name, String description, int vendor, int dispatchWidth, List<String> units) {
        models.add(new Model(name, description, vendor, dispatchWidth, List.copyOf(units)));
        return models.size() - 1;
    }

    /** Names a CPU that uses {@code model}. */
    public void cpu(String cpu, int model) {
        Objects.checkIndex(model, models.size());
        if (cpus.putIfAbsent(cpu, model) != null) {
            throw new IllegalArgumentException("CPU " + cpu + " added twice");
        }
    }

    /** What instructions of a generic shape cost on a model. */
    public void generic(String shape, int model, InstructionCosts.Cost cost) {
        put(new Shape(false, shape), model, cost);
    }

    /** What instructions of a specific shape, of {@code generic}'s group, cost on a model. */
    public void specific(String shape, String generic, int model, InstructionCosts.Cost cost) {
        String previous = genericOf.putIfAbsent(shape, generic);
        if (previous != null && !previous.equals(generic)) {
            throw new IllegalArgumentException(shape + " has two generic shapes: " + previous + ", " + generic);
        }
        put(new Shape(true, shape), model, cost);
    }

    /**
     * The form IDs the file will have, by shape, as they stand: forms are the shapes given so
     * far, generic then specific, each in UTF-8 order, from 1. For building a decode tree,
     * once every cost is in.
     */
    public Map<String, Integer> formIds(boolean specific) {
        Map<String, Integer> ids = new HashMap<>();
        int id = 1;
        for (Shape shape : costs.keySet()) {
            if (shape.specific() == specific) {
                ids.put(shape.name(), id);
            }
            id++;
        }
        return ids;
    }

    /** How a decode tree's nodes are written (ILX §4.2). */
    public enum Nodes {
        /** 2^width child words, indexed by the field's value. */
        DENSE,
        /** The values where the child changes (run starts) and a child word per run, binary searched. */
        RUNS
    }

    /** {@link #tree(DecodeTree, Nodes)} with runs nodes. */
    public void tree(DecodeTree tree) {
        tree(tree, Nodes.RUNS);
    }

    /**
     * Finds forms with a decode tree ({@code TREE}, with form names in {@code FORM}), its nodes
     * written as {@code nodes}. Its forms must be {@link #formIds}'s, so no cost may be added
     * after it.
     */
    public void tree(DecodeTree tree, Nodes nodes) {
        this.tree = tree;
        this.nodes = nodes;
        this.treeForms = costs.size() + 1;
    }

    private int treeForms;
    private Nodes nodes;
    private Map<Integer, Integer> alternates = Map.of();
    private byte[] mrmp;

    /**
     * Each form's alternate ({@code ALTF}, §4.4): the form a leaf with a predicate gives when
     * the predicate holds. Forms are {@link #formIds}'s.
     */
    public void alternates(Map<Integer, Integer> alternates) {
        this.alternates = Map.copyOf(alternates);
    }

    /** The x86 ModRM-presence bitmap ({@code MRMP}, §6.6), needed with an x86 decode tree. */
    public void modRmPresence(byte[] mrmp) {
        if (mrmp.length != X86Key.MRMP_SIZE) {
            throw new IllegalArgumentException("MRMP of " + mrmp.length + " bytes");
        }
        this.mrmp = mrmp.clone();
    }

    /** The optional {@code PROV} section: JSON describing the sources. */
    public void provenance(String json) {
        provenance = json;
    }

    private void put(Shape shape, int model, InstructionCosts.Cost cost) {
        Objects.checkIndex(model, models.size());
        if (tree != null) {
            throw new IllegalStateException("costs added after the decode tree");
        }
        for (String unit : cost.pressure().keySet()) {
            if (!models.get(model).units().contains(unit)) {
                throw new IllegalArgumentException(shape.name() + ": unit " + unit + " isn't "
                        + models.get(model).name() + "'s");
            }
        }
        if (costs.computeIfAbsent(shape, s -> new HashMap<>()).putIfAbsent(model, cost) != null) {
            throw new IllegalArgumentException(shape + " costed twice on " + models.get(model).name());
        }
    }

    /** The file. */
    public byte[] toBytes() {
        Strings strings = new Strings();
        strings.intern("UNKNOWN");
        int planeCount = PLANES.size();
        int modelCount = models.size();
        if (modelCount > 0xFFFE) {
            throw new IllegalStateException("too many models");
        }

        // Forms: UNKNOWN, then the shapes in (generic, specific; UTF-8) order.
        List<Shape> forms = new ArrayList<>(costs.keySet());
        int formCount = forms.size() + 1;
        if (formCount > 0xFFFF) {
            throw new IllegalStateException("too many forms: " + formCount);
        }

        // Pressure lists, interned; list 0 is empty.
        Map<List<Integer>, Integer> pressureIds = new LinkedHashMap<>();
        pressureIds.put(List.of(), 0);

        // Rows, interned; row 0 is all unknown.
        Map<String, Integer> rowIds = new LinkedHashMap<>();
        char[] unknown = new char[planeCount * modelCount];
        for (int p = 0; p < planeCount; p++) {
            for (int m = 0; m < modelCount; m++) {
                unknown[p * modelCount + m] = (char) (p == 0 ? 0x0F00 : LatencyIndex.NONE);
            }
        }
        rowIds.put(new String(unknown), 0);
        int[] formRows = new int[formCount];
        Map<String, Shape> genericShapes = new HashMap<>();
        for (Shape shape : forms) {
            if (!shape.specific()) {
                genericShapes.put(shape.name(), shape);
            }
        }
        for (int f = 1; f < formCount; f++) {
            Shape shape = forms.get(f - 1);
            Map<Integer, InstructionCosts.Cost> own = costs.get(shape);
            Shape generic = shape.specific() ? genericShapes.get(genericOf.get(shape.name())) : null;
            Map<Integer, InstructionCosts.Cost> fallback = generic == null ? Map.of() : costs.get(generic);
            char[] row = unknown.clone();
            for (int m = 0; m < modelCount; m++) {
                InstructionCosts.Cost cost = own.getOrDefault(m, fallback.get(m));
                if (cost != null) {
                    int[] cells = cells(cost, models.get(m), pressureIds);
                    for (int p = 0; p < planeCount; p++) {
                        row[p * modelCount + m] = (char) cells[p];
                    }
                }
            }
            formRows[f] = rowIds.computeIfAbsent(new String(row), r -> rowIds.size());
        }
        if (rowIds.size() > 0xFFFF) {
            throw new IllegalStateException("too many rows: " + rowIds.size());
        }

        Sections sections = new Sections();
        // PLAN: nameStr, encoding, flags, denominator, reserved.
        ByteBuffer plan = buffer(planeCount * LatencyIndex.PLANE_SIZE);
        int[] encodings = {LatencyIndex.Encoding.LATENCY.code, LatencyIndex.Encoding.FIXED.code,
                LatencyIndex.Encoding.FIXED.code, LatencyIndex.Encoding.BITS.code, LatencyIndex.Encoding.INDEX.code};
        int[] denominators = {1, DENOMINATOR, 1, 1, 1};
        for (int p = 0; p < planeCount; p++) {
            plan.putInt(strings.intern(PLANES.get(p))).putShort((short) encodings[p]).putShort((short) 0)
                    .putInt(denominators[p]).putInt(0);
        }
        // MODL and UNIT.
        ByteBuffer modl = buffer(modelCount * LatencyIndex.MODEL_SIZE);
        List<Integer> units = new ArrayList<>();
        for (Model model : models) {
            modl.putInt(strings.intern(model.name())).putInt(strings.intern(model.description()))
                    .putShort((short) model.vendor()).putShort((short) 0).putShort((short) model.dispatchWidth())
                    .putShort((short) model.units().size()).putInt(units.size()).putInt(0);
            for (String unit : model.units()) {
                units.add(strings.intern(unit));
            }
        }
        ByteBuffer unit = buffer(4 * units.size());
        units.forEach(unit::putInt);
        // CPUN.
        ByteBuffer cpun = buffer(cpus.size() * LatencyIndex.CPU_SIZE);
        cpus.forEach((cpu, model) -> cpun.putInt(strings.intern(cpu)).putShort((short) (int) model).putShort((short) 0));
        // FORM: each form's name in STRS.
        if (tree == null) {
            throw new IllegalStateException("no decode tree");
        }
        if (treeForms != formCount) {
            throw new IllegalStateException("forms changed after the decode tree");
        }
        ByteBuffer form = buffer(formCount * LatencyIndex.FORM_SIZE);
        form.putInt(strings.intern("UNKNOWN")).putInt(0);
        for (Shape shape : forms) {
            form.putInt(strings.intern(shape.name())).putInt(0);
        }
        // ALTF, ROWI.
        ByteBuffer altf = buffer(2 * formCount);
        ByteBuffer rowi = buffer(2 * formCount);
        for (int f = 0; f < formCount; f++) {
            altf.putShort((short) (int) alternates.getOrDefault(f, LatencyIndex.NONE));
            rowi.putShort((short) formRows[f]);
        }
        // ROWS.
        ByteBuffer rows = buffer(2 * rowIds.size() * planeCount * modelCount);
        for (String row : rowIds.keySet()) {
            for (char cell : row.toCharArray()) {
                rows.putShort((short) cell);
            }
        }
        // PRES: count, denominator, starts[count + 1], then (unit, cycles) pairs.
        int entries = pressureIds.keySet().stream().mapToInt(list -> list.size() / 2).sum();
        ByteBuffer pres = buffer(8 + 4 * (pressureIds.size() + 1) + 4 * entries);
        pres.putInt(pressureIds.size()).putInt(DENOMINATOR);
        int start = 0;
        for (List<Integer> list : pressureIds.keySet()) {
            pres.putInt(start);
            start += list.size() / 2;
        }
        pres.putInt(start);
        for (List<Integer> list : pressureIds.keySet()) {
            for (int value : list) {
                pres.putShort((short) value);
            }
        }

        sections.add("STRS", strings.bytes());
        sections.add("PLAN", plan);
        sections.add("MODL", modl);
        sections.add("UNIT", unit);
        sections.add("CPUN", cpun);
        sections.add("FORM", form);
        List<Integer> order = tree.preorder();
        if (order.isEmpty()) {
            throw new IllegalStateException("a decode tree with no node: every key has one form");
        }
        int treeSize = 0;
        for (int node : order) {
            treeSize += nodeSize(node);
        }
        sections.add("TREE", treeSize, offset -> treeBytes(order, offset, formCount));
        if (architecture.equals("x86_64")) {
            if (mrmp == null) {
                throw new IllegalStateException("an x86 decode tree needs MRMP");
            }
            sections.add("MRMP", mrmp);
        }
        sections.add("ALTF", altf);
        sections.add("ROWI", rowi);
        sections.add("ROWS", rows);
        sections.add("PRES", pres);
        if (provenance != null) {
            sections.add("PROV", provenance.getBytes(StandardCharsets.UTF_8));
        }
        return sections.file(architecture.equals("x86_64") ? LatencyIndex.ARCH_X86_64 : LatencyIndex.ARCH_AARCH64,
                formCount, modelCount, planeCount, rowIds.size(), tree.depth());
    }

    // A node's run starts: the values where its child differs from the previous value's.
    private int[] runStarts(int node) {
        int[] children = tree.children(node);
        int count = 0;
        int[] starts = new int[children.length];
        for (int i = 0; i < children.length; i++) {
            if (i == 0 || children[i] != children[i - 1]) {
                starts[count++] = i;
            }
        }
        return Arrays.copyOf(starts, count);
    }

    private int nodeSize(int node) {
        if (nodes == Nodes.DENSE) {
            return 4 + (4 << tree.width(node));
        }
        int runs = runStarts(node).length;
        return 4 + ((runs + 3) & ~3) + 4 * runs;
    }

    // TREE (§4.2): nodes in `order`, at `offset` in the file; child words are absolute offsets.
    private byte[] treeBytes(List<Integer> order, int offset, int formCount) {
        Map<Integer, Integer> at = new HashMap<>();
        int position = offset;
        int size = 0;
        for (int node : order) {
            at.put(node, position);
            position += nodeSize(node);
            size += nodeSize(node);
        }
        ByteBuffer bytes = buffer(size);
        for (int node : order) {
            int header = tree.shift(node) | tree.width(node) << 5;
            int[] children = tree.children(node);
            int[] starts;
            if (nodes == Nodes.DENSE) {
                bytes.putInt(header);
                starts = new int[children.length];
                Arrays.setAll(starts, i -> i);
            } else {
                starts = runStarts(node);
                bytes.putInt(header | LatencyIndex.RUNS | (starts.length - 1) << LatencyIndex.RUN_COUNT_SHIFT);
                for (int start : starts) {
                    bytes.put((byte) start);
                }
                while (bytes.position() % 4 != 0) {
                    bytes.put((byte) 0);
                }
            }
            for (int start : starts) {
                int child = children[start];
                if ((child & DecodeTree.LEAF) != 0) {
                    if ((child & 0xFFFF) >= formCount) {
                        throw new IllegalStateException("decode tree form " + (child & 0xFFFF) + " out of range");
                    }
                    bytes.putInt(child);
                } else {
                    bytes.putInt(at.get(child));
                }
            }
        }
        return bytes.array();
    }

    // One cell per plane, in PLANES' order.
    private static int[] cells(InstructionCosts.Cost cost, Model model, Map<List<Integer>, Integer> pressureIds) {
        int latency = cost.latency();
        if (latency < 0) {
            throw new IllegalArgumentException("negative latency " + latency);
        }
        int latencyCell = Math.min(latency, 255) | LatencyIndex.Kind.MODELLED.code << 8 | (latency > 255 ? 0x1000 : 0);
        List<Integer> pressure = new ArrayList<>();
        // In the model's unit order, so equal pressure gives one list.
        for (int u = 0; u < model.units().size(); u++) {
            Double cycles = cost.pressure().get(model.units().get(u));
            if (cycles != null) {
                pressure.add(u);
                pressure.add(fixed(cycles, DENOMINATOR));
            }
        }
        int pressureId = pressureIds.computeIfAbsent(List.copyOf(pressure), p -> pressureIds.size());
        if (pressureId >= LatencyIndex.NONE) {
            throw new IllegalStateException("too many pressure lists");
        }
        return new int[] {latencyCell, fixed(cost.reciprocalThroughput(), DENOMINATOR), fixed(cost.microOps(), 1),
                (cost.mayLoad() ? FLAG_MAY_LOAD : 0) | (cost.mayStore() ? FLAG_MAY_STORE : 0), pressureId};
    }

    // A value rounded to the nearest 1/denominator (within 1/240 of a cycle for 120ths: exact
    // for the fractions LLVM's models use, and for llvm-mca's two-decimal printing of them,
    // 10.33 for 31/3), refusing what doesn't fit.
    static int fixed(double value, int denominator) {
        long rounded = Math.round(value * denominator);
        if (!(value >= 0) || rounded >= LatencyIndex.NONE) {
            throw new IllegalArgumentException(value + " can't be stored in 1/" + denominator + "ths");
        }
        return (int) rounded;
    }

    private static ByteBuffer buffer(int size) {
        return ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN);
    }

    // STRS: u16 length-prefixed UTF-8 strings, offset 0 the empty string.
    private static final class Strings {
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private final Map<String, Integer> offsets = new HashMap<>();

        Strings() {
            intern("");
        }

        int intern(String string) {
            return offsets.computeIfAbsent(string, s -> {
                byte[] encoded = s.getBytes(StandardCharsets.UTF_8);
                if (encoded.length > 0xFFFF) {
                    throw new IllegalArgumentException("string too long");
                }
                int offset = bytes.size();
                bytes.write(encoded.length & 0xFF);
                bytes.write(encoded.length >>> 8);
                bytes.write(encoded, 0, encoded.length);
                return offset;
            });
        }

        byte[] bytes() {
            return bytes.toByteArray();
        }
    }

    private static final class Sections {
        private final List<String> tags = new ArrayList<>();
        private final List<Integer> lengths = new ArrayList<>();
        // Each section's content, given where it starts in the file.
        private final List<java.util.function.IntFunction<byte[]>> contents = new ArrayList<>();

        void add(String tag, ByteBuffer content) {
            if (content.hasRemaining()) {
                throw new IllegalStateException(tag + " not filled");
            }
            add(tag, content.array());
        }

        void add(String tag, byte[] content) {
            add(tag, content.length, offset -> content);
        }

        void add(String tag, int length, java.util.function.IntFunction<byte[]> content) {
            tags.add(tag);
            lengths.add(length);
            contents.add(content);
        }

        byte[] file(int arch, int forms, int models, int planes, int rows, int depth) {
            int directoryEnd = LatencyIndex.HEADER_SIZE + LatencyIndex.DIRECTORY_ENTRY_SIZE * tags.size();
            int[] offsets = new int[tags.size()];
            int length = align(directoryEnd);
            int root = 0;
            for (int i = 0; i < tags.size(); i++) {
                offsets[i] = length;
                if (tags.get(i).equals("TREE")) {
                    root = length;
                }
                length = align(length + lengths.get(i));
            }
            ByteBuffer file = buffer(length);
            file.putInt(LatencyIndex.MAGIC).putShort((short) LatencyIndex.MAJOR_VERSION)
                    .putShort((short) LatencyIndex.MINOR_VERSION).put((byte) arch).put((byte) depth)
                    .putShort((short) tags.size()).putInt(forms).putShort((short) models).putShort((short) planes)
                    .putInt(rows).putInt(root).putInt(0).putLong(length);
            file.position(LatencyIndex.HEADER_SIZE);
            for (int i = 0; i < tags.size(); i++) {
                file.putInt(LatencyIndex.tag(tags.get(i))).putInt(0).putInt(offsets[i]).putInt(lengths.get(i));
            }
            for (int i = 0; i < tags.size(); i++) {
                byte[] content = contents.get(i).apply(offsets[i]);
                if (content.length != lengths.get(i)) {
                    throw new IllegalStateException(tags.get(i) + " is " + content.length + " bytes, not " + lengths.get(i));
                }
                file.position(offsets[i]);
                file.put(content);
            }
            CRC32C crc = new CRC32C();
            crc.update(file.array(), LatencyIndex.HEADER_SIZE, length - LatencyIndex.HEADER_SIZE);
            file.putInt(40, (int) crc.getValue());
            return file.array();
        }

        private static int align(int offset) {
            return (offset + LatencyIndex.ALIGNMENT - 1) / LatencyIndex.ALIGNMENT * LatencyIndex.ALIGNMENT;
        }
    }
}
