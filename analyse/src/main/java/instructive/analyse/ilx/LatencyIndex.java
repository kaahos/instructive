package instructive.analyse.ilx;

import instructive.disassemble.Instruction;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32C;

/**
 * An Instruction Latency Index (ILX) file, as {@code analyse/ILX.md} specifies it: the costs
 * of instruction forms on each of an architecture's microarchitecture models, one row of
 * cells per form, rows shared by forms that cost the same everywhere.
 *
 * <p>Forms are found by walking a decode DAG ({@code TREE}) keyed by the instruction's
 * encoding: the word on AArch64 ({@link #formA64(int)}), a canonical key of its bytes on
 * x86-64 ({@link #formX86}, ILX §3.2); {@link #form(Instruction)} picks one. Why a DAG, and
 * why these node layouts, is in {@code analyse/FORM-LOOKUP.md}. Opening a file indexes its form
 * names, one {@code int} per form, and checks its DAG once. It reads a byte array, wrapped
 * little-endian; every lookup reads the buffer in place, and only methods returning strings
 * or collections allocate. It is immutable and safe to share between threads.
 */
public final class LatencyIndex {
    /** The major version this reader understands. */
    public static final int MAJOR_VERSION = 1;
    /** The minor version this writer produces. */
    public static final int MINOR_VERSION = 0;
    /** {@code "ILXF"}, little-endian. */
    static final int MAGIC = 0x46584C49;
    static final int HEADER_SIZE = 64;
    static final int DIRECTORY_ENTRY_SIZE = 16;
    static final int ALIGNMENT = 64;
    static final int ARCH_X86_64 = 1;
    static final int ARCH_AARCH64 = 2;
    static final int MODEL_SIZE = 24;
    static final int PLANE_SIZE = 16;
    static final int CPU_SIZE = 8;
    static final int FORM_SIZE = 8;
    static final int MAX_DEPTH = 32;
    /** Node header bit marking a runs node (§4.2): run starts and a child per run, not 2^width children. */
    static final int RUNS = 1 << 9;
    static final int RUN_COUNT_SHIFT = 10;

    /** A cell or index that holds nothing: no data for this model. */
    public static final int NONE = 0xFFFF;
    /** The reserved form of anything not in the file. */
    public static final int UNKNOWN_FORM = 0;

    /** A latency cell's qualifier (§5.2). */
    public enum Kind {
        EXACT(0), UPPER_BOUND(1), RANGE_MAX(2), DATA_DEPENDENT(3), ESTIMATED(4), MODELLED(5), UNSUPPORTED(14),
        UNKNOWN(15);

        final int code;

        Kind(int code) {
            this.code = code;
        }

        static Kind of(int code) {
            for (Kind kind : values()) {
                if (kind.code == code) {
                    return kind;
                }
            }
            throw new IllegalArgumentException("reserved kind " + code);
        }
    }

    /** How a plane's cells are encoded (§5.3). */
    public enum Encoding {
        /** §5.2: a latency in cycles up to 255, a kind and a saturation bit. */
        LATENCY(0),
        /** An unsigned number of {@code 1 / denominator} units; {@link #NONE} for no data. */
        FIXED(1),
        /** An index into a table the plane names; {@link #NONE} for no data. */
        INDEX(2),
        /** Flags; {@link #NONE} for no data. */
        BITS(3);

        final int code;

        Encoding(int code) {
            this.code = code;
        }

        static Encoding of(int code) {
            for (Encoding encoding : values()) {
                if (encoding.code == code) {
                    return encoding;
                }
            }
            throw new IllegalArgumentException("unknown plane encoding " + code);
        }
    }

    private final ByteBuffer buffer;
    private final String architecture;
    private final int forms;
    private final int models;
    private final int planes;
    private final int rows;
    private final Map<String, Section> sections;
    private final int strs;
    private final int plan;
    private final int modl;
    private final int unit;
    private final int[] names;
    private volatile Map<String, Integer> formsByName;
    private final int root;
    private final int alternates;
    private final byte[] mrmp;
    private final int rowIndex;
    private final int rowCells;
    private final int pressureCount;
    private final int pressureDenominator;
    private final int pressureStarts;
    private final int pressureEntries;
    private final Map<String, Integer> planeIds;
    private final Map<String, Integer> cpus;

    private record Section(int offset, int length) {}

    private LatencyIndex(ByteBuffer buffer) {
        this.buffer = buffer;
        if (buffer.capacity() < HEADER_SIZE || buffer.getInt(0) != MAGIC) {
            throw new IllegalArgumentException("not an ILX file");
        }
        int major = u16(4);
        if (major != MAJOR_VERSION) {
            throw new IllegalArgumentException("ILX version " + major + "." + u16(6) + " (this reads " + MAJOR_VERSION
                    + ".x)");
        }
        long fileLength = buffer.getLong(32);
        if (fileLength != buffer.capacity()) {
            throw new IllegalArgumentException("ILX file is " + buffer.capacity() + " bytes, header says " + fileLength);
        }
        CRC32C crc = new CRC32C();
        crc.update(buffer.duplicate().position(HEADER_SIZE));
        if ((int) crc.getValue() != buffer.getInt(40)) {
            throw new IllegalArgumentException("ILX checksum mismatch");
        }
        architecture = switch (u8(8)) {
            case ARCH_X86_64 -> "x86_64";
            case ARCH_AARCH64 -> "aarch64";
            default -> throw new IllegalArgumentException("ILX architecture " + u8(8));
        };
        forms = buffer.getInt(12);
        models = u16(16);
        planes = u16(18);
        rows = buffer.getInt(20);
        int sectionCount = u16(10);
        sections = new HashMap<>();
        for (int i = 0; i < sectionCount; i++) {
            int entry = HEADER_SIZE + i * DIRECTORY_ENTRY_SIZE;
            String tag = tag(buffer.getInt(entry));
            int offset = buffer.getInt(entry + 8);
            int length = buffer.getInt(entry + 12);
            if (offset < 0 || length < 0 || offset % ALIGNMENT != 0 || (long) offset + length > fileLength) {
                throw new IllegalArgumentException("ILX section " + tag + " out of bounds");
            }
            sections.put(tag, new Section(offset, length));
        }
        strs = section("STRS", -1).offset();
        plan = section("PLAN", planes * PLANE_SIZE).offset();
        modl = section("MODL", models * MODEL_SIZE).offset();
        unit = section("UNIT", -1).offset();
        section("ALTF", forms * 2);
        rowIndex = section("ROWI", forms * 2).offset();
        rowCells = section("ROWS", rows * planes * models * 2).offset();
        alternates = section("ALTF", forms * 2).offset();
        names = new int[forms];
        names[0] = -1;
        int form = section("FORM", forms * FORM_SIZE).offset();
        for (int f = 1; f < forms; f++) {
            names[f] = stringAt(buffer.getInt(form + FORM_SIZE * f));
        }
        root = buffer.getInt(24);
        int maxDepth = u8(9);
        if (maxDepth > MAX_DEPTH) {
            throw new IllegalArgumentException("ILX maxDepth " + maxDepth);
        }
        if (architecture.equals("x86_64")) {
            Section bitmap = section("MRMP", X86Key.MRMP_SIZE);
            mrmp = new byte[X86Key.MRMP_SIZE];
            buffer.get(bitmap.offset(), mrmp);
        } else {
            mrmp = null;
        }
        checkTree(section("TREE", -1), root, maxDepth);
        Section pres = section("PRES", -1);
        pressureCount = buffer.getInt(pres.offset());
        pressureDenominator = buffer.getInt(pres.offset() + 4);
        pressureStarts = pres.offset() + 8;
        pressureEntries = pressureStarts + 4 * (pressureCount + 1);
        if (pressureEntries + 4L * buffer.getInt(pressureStarts + 4 * pressureCount) > pres.offset() + pres.length()) {
            throw new IllegalArgumentException("ILX PRES entries out of bounds");
        }
        Map<String, Integer> planeIds = new LinkedHashMap<>();
        for (int p = 0; p < planes; p++) {
            planeIds.put(string(buffer.getInt(plan + p * PLANE_SIZE)), p);
            Encoding.of(u16(plan + p * PLANE_SIZE + 4));
        }
        this.planeIds = Collections.unmodifiableMap(planeIds);
        Section cpun = section("CPUN", -1);
        Map<String, Integer> cpus = new LinkedHashMap<>();
        for (int at = cpun.offset(); at < cpun.offset() + cpun.length(); at += CPU_SIZE) {
            cpus.put(string(buffer.getInt(at)), check(u16(at + 4), models, "CPUN model"));
        }
        this.cpus = Collections.unmodifiableMap(cpus);
        for (int f = 0; f < forms; f++) {
            check(u16(rowIndex + 2 * f), rows, "ROWI row");
            int alternate = u16(alternates + 2 * f);
            if (alternate != NONE) {
                check(alternate, forms, "ALTF form");
            }
        }
    }

    /** Reads an ILX file's bytes, validating it as §9.2 asks. */
    public static LatencyIndex read(byte[] bytes) {
        return new LatencyIndex(ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asReadOnlyBuffer()
                .order(ByteOrder.LITTLE_ENDIAN));
    }

    /** The architecture, as {@code os.arch} names it: {@code x86_64} or {@code aarch64}. */
    public String architecture() {
        return architecture;
    }

    public int formCount() {
        return forms;
    }

    public int modelCount() {
        return models;
    }

    public int planeCount() {
        return planes;
    }

    public int rowCount() {
        return rows;
    }

    /** A plane's ID by name, or -1. */
    public int planeId(String name) {
        return planeIds.getOrDefault(name, -1);
    }

    public Encoding encoding(int plane) {
        return Encoding.of(u16(plan + PLANE_SIZE * check(plane, planes, "plane") + 4));
    }

    /** What a {@link Encoding#FIXED} plane's values are divided by. */
    public int denominator(int plane) {
        return buffer.getInt(plan + PLANE_SIZE * check(plane, planes, "plane") + 8);
    }

    public String modelName(int model) {
        return string(buffer.getInt(model(model)));
    }

    public String modelDescription(int model) {
        return string(buffer.getInt(model(model) + 4));
    }

    public int vendor(int model) {
        return u16(model(model) + 8);
    }

    /** Micro-ops the model dispatches per cycle. */
    public int dispatchWidth(int model) {
        return u16(model(model) + 12);
    }

    /** The model's execution units, which {@link #pressureUnit} indexes. */
    public List<String> units(int model) {
        int at = model(model);
        int count = u16(at + 14);
        int first = buffer.getInt(at + 16);
        List<String> units = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            units.add(string(buffer.getInt(unit + 4 * (first + i))));
        }
        return Collections.unmodifiableList(units);
    }

    /** Every CPU name the file knows, with its model, in the file's order. */
    public Map<String, Integer> cpus() {
        return cpus;
    }

    // §4.5: every node in TREE and aligned, its width 1..8, a runs node's starts ascending
    // from 0 within the field, no path deeper than maxDepth (which also rules out cycles), leaf
    // forms in range, predicates defined (A64's 1..3, with an alternate form). Each node is
    // checked once.
    private void checkTree(Section section, int node, int maxDepth) {
        // By node (a 4-byte aligned offset in the section), its height + 1; 0 until known.
        int[] heights = new int[(section.offset() + section.length()) / 4 + 1];
        int height = height(section, node, maxDepth, heights);
        if (height > maxDepth) {
            throw new IllegalArgumentException("ILX TREE deeper than maxDepth " + maxDepth);
        }
    }

    private int height(Section section, int node, int budget, int[] heights) {
        if (node >= 0 && node % 4 == 0 && node / 4 < heights.length && heights[node / 4] > 0) {
            return heights[node / 4] - 1;
        }
        if (budget <= 0) {
            throw new IllegalArgumentException("ILX TREE deeper than maxDepth, or cyclic");
        }
        if (node < section.offset() || node % 4 != 0 || node + 4 > section.offset() + section.length()) {
            throw new IllegalArgumentException("ILX TREE node " + node + " out of bounds");
        }
        int header = buffer.getInt(node);
        int width = (header >>> 5) & 0xF;
        boolean runs = (header & RUNS) != 0;
        int count = runs ? ((header >>> RUN_COUNT_SHIFT) & 0xFF) + 1 : 1 << Math.min(width, 8);
        int children = node + 4 + (runs ? (count + 3) & ~3 : 0);
        if (width < 1 || width > 8 || (header >>> (runs ? 18 : 9)) != 0 || count > 1 << width
                || children + 4L * count > section.offset() + section.length()) {
            throw new IllegalArgumentException("ILX TREE node " + node + " malformed");
        }
        if (runs) {
            for (int i = 0; i < count; i++) {
                int start = buffer.get(node + 4 + i) & 0xFF;
                if (i == 0 ? start != 0 : start <= (buffer.get(node + 3 + i) & 0xFF)) {
                    throw new IllegalArgumentException("ILX TREE node " + node + " run starts out of order");
                }
            }
        }
        int height = 0;
        for (int i = 0; i < count; i++) {
            int child = buffer.getInt(children + 4 * i);
            if (child < 0) {
                int form = child & 0xFFFF;
                int predicate = (child >>> 16) & 0xF;
                if (form >= forms || (child & 0x7FF0_0000) != 0) {
                    throw new IllegalArgumentException("ILX TREE leaf " + Integer.toHexString(child) + " malformed");
                }
                int defined = architecture.equals("aarch64") ? 3 : X86Key.PREDICATES;
                if (predicate != 0 && (predicate > defined || u16(alternates + 2 * form) == NONE)) {
                    throw new IllegalArgumentException("ILX TREE predicate " + predicate + " undefined");
                }
            } else {
                height = Math.max(height, height(section, child, budget - 1, heights));
            }
        }
        heights[node / 4] = height + 2;
        return height + 1;
    }

    /**
     * The form of a decoded instruction of the file's architecture, from its encoding, or
     * {@link #UNKNOWN_FORM}. The form of an instruction that didn't decode is unspecified in
     * the DAG (§8.6), so it is UNKNOWN.
     */
    public int form(Instruction instruction) {
        if (!instruction.isDecoded()) {
            return UNKNOWN_FORM;
        }
        return mrmp == null ? formA64(instruction.word())
                : formX86(instruction.encodingLow(), instruction.encodingHigh(), instruction.length());
    }

    /** The form of an AArch64 instruction word: a walk of the decode DAG (§7). */
    public int formA64(int word) {
        if (!architecture.equals("aarch64")) {
            throw new IllegalStateException("not an AArch64 file");
        }
        int child = leaf(word);
        int form = child & 0xFFFF;
        int predicate = (child >>> 16) & 0xF;
        if (predicate != 0 && a64Predicate(predicate, word)) {
            form = u16(alternates + 2 * form);
        }
        return form;
    }

    /**
     * The form of the x86-64 instruction in the first {@code length} bytes of {@code low} and
     * {@code high} (little-endian, as {@code Instruction.encodingLow()}/{@code encodingHigh()}
     * hold them): its canonical key (§3.2) down the decode DAG, or {@link #UNKNOWN_FORM} if it
     * has none.
     */
    public int formX86(long low, long high, int length) {
        if (mrmp == null) {
            throw new IllegalStateException("not an x86-64 file");
        }
        long canonical = X86Key.canonicalise(low, high, length, mrmp);
        if (canonical == X86Key.UNKNOWN) {
            return UNKNOWN_FORM;
        }
        int child = leaf(X86Key.key(canonical));
        int form = child & 0xFFFF;
        int predicate = (child >>> 16) & 0xF;
        if (predicate != 0 && X86Key.predicate(predicate, canonical)) {
            form = u16(alternates + 2 * form);
            if (predicate == 6 && X86Key.predicate(4, canonical) && u16(alternates + 2 * form) != NONE) {
                form = u16(alternates + 2 * form);
            }
        }
        return form;
    }

    /** The ModRM-presence bitmap of an x86-64 file (§6.6), a copy. */
    public byte[] modRmPresence() {
        if (mrmp == null) {
            throw new IllegalStateException("not an x86-64 file");
        }
        return mrmp.clone();
    }

    // The leaf child word for a key.
    private int leaf(int word) {
        int node = root;
        int child;
        while (true) {
            int header = buffer.getInt(node);
            int value = (word >>> (header & 31)) & ((1 << ((header >>> 5) & 15)) - 1);
            if ((header & RUNS) == 0) {
                child = buffer.getInt(node + 4 + 4 * value);
            } else {
                // The last run starting at or before the value: starts are ascending from 0.
                // A binary search narrows it to at most 8 runs from `base` (start[base] <= value
                // throughout), then those are counted at once: one load for the last 3 steps,
                // whose branches mispredict most.
                int count = ((header >>> RUN_COUNT_SHIFT) & 0xFF) + 1;
                int starts = node + 4;
                int base = 0;
                int n = count;
                while (n > 8) {
                    int half = n >>> 1;
                    if ((buffer.get(starts + base + half) & 0xFF) <= value) {
                        base += half;
                    }
                    n -= half;
                }
                if (n > 1) {
                    base += atOrBelow(buffer.getLong(starts + base), value, n) - 1;
                }
                child = buffer.getInt(starts + ((count + 3) & ~3) + 4 * base);
            }
            if (child < 0) {
                return child;
            }
            node = child;
        }
    }

    // How many of the first n (2..8) bytes of `bytes` (little-endian) are at most `value`:
    // compared in 16-bit lanes, (0x100 + value) - byte keeps bit 8 exactly when byte <= value,
    // and no lane borrows from the next. Reading 8 bytes from a runs node's starts may take in
    // padding and children, which the mask leaves out; the node has at least two children, so
    // the read stays inside it.
    private static int atOrBelow(long bytes, int value, int n) {
        long threshold = (0x100L + value) * 0x0001_0001_0001_0001L;
        long even = (threshold - (bytes & 0x00FF_00FF_00FF_00FFL)) & 0x0100_0100_0100_0100L;
        long odd = (threshold - ((bytes >>> 8) & 0x00FF_00FF_00FF_00FFL)) & 0x0100_0100_0100_0100L;
        long mask = n == 8 ? -1L : (1L << (8 * n)) - 1;
        // Byte 2j's bit is 16j + 8 in `even`, byte 2j + 1's is 16j in `odd`.
        return Long.bitCount(even & mask << 8) + Long.bitCount(odd & mask);
    }

    // §4.4's A64 predicates.
    private static boolean a64Predicate(int predicate, int word) {
        int rn = (word >>> 5) & 31;
        int rm = (word >>> 16) & 31;
        return switch (predicate) {
            case 1 -> rn == rm;
            case 2 -> rn == 31;
            case 3 -> rm == 31;
            default -> false;
        };
    }

    /** A form's shape ({@code UNKNOWN} for form 0). */
    public String formName(int form) {
        check(form, forms, "form");
        return form == UNKNOWN_FORM ? "UNKNOWN" : readString(names[form]);
    }

    /**
     * The form named {@code name} (its shape, as {@link #formName} gives it), or
     * {@link #UNKNOWN_FORM}: for tests and tools; the names are indexed on the first call.
     */
    public int formNamed(String name) {
        Map<String, Integer> byName = formsByName;
        if (byName == null) {
            byName = new HashMap<>();
            for (int f = 1; f < forms; f++) {
                byName.put(readString(names[f]), f);
            }
            formsByName = byName;
        }
        return byName.getOrDefault(name, UNKNOWN_FORM);
    }

    /** The row of cells a form uses. */
    public int row(int form) {
        return u16(rowIndex + 2 * form);
    }

    /** A form's raw cell for a model and plane. */
    public int cell(int form, int model, int plane) {
        return rowCell(row(form), model, plane);
    }

    /** A row's raw cell for a model and plane. */
    public int rowCell(int row, int model, int plane) {
        return u16(rowCells + 2 * ((row * planes + plane) * models + model));
    }

    /** A {@link Encoding#LATENCY} cell's value in cycles (255 if saturated). */
    public static int value(int cell) {
        return cell & 0xFF;
    }

    public static Kind kind(int cell) {
        return Kind.of((cell >>> 8) & 0xF);
    }

    public static boolean saturated(int cell) {
        return (cell & 0x1000) != 0;
    }

    /** How many units a pressure list (a {@code PRESSURE} plane's index) occupies. */
    public int pressureLength(int index) {
        return pressureStart(index + 1) - pressureStart(index);
    }

    /** The {@code i}th unit of a pressure list, an index into its model's {@link #units}. */
    public int pressureUnit(int index, int i) {
        return u16(pressureEntries + 4 * (pressureStart(index) + i));
    }

    /** The cycles the {@code i}th unit of a pressure list is busy. */
    public double pressureCycles(int index, int i) {
        return (double) u16(pressureEntries + 4 * (pressureStart(index) + i) + 2) / pressureDenominator;
    }

    private int pressureStart(int index) {
        return buffer.getInt(pressureStarts + 4 * check(index, pressureCount + 1, "pressure list"));
    }

    private int model(int model) {
        return modl + MODEL_SIZE * check(model, models, "model");
    }

    private String string(int offset) {
        return readString(strs + offset);
    }

    // The absolute position of the STRS string at `offset`, checked.
    private int stringAt(int offset) {
        Section section = section("STRS", -1);
        if (offset < 0 || offset + 2 > section.length() || offset + 2 + u16(strs + offset) > section.length()) {
            throw new IllegalArgumentException("ILX string offset " + offset + " out of bounds");
        }
        return strs + offset;
    }

    private String readString(int at) {
        byte[] bytes = new byte[u16(at)];
        buffer.get(at + 2, bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private Section section(String tag, int length) {
        Section section = sections.get(tag);
        if (section == null) {
            throw new IllegalArgumentException("ILX file has no " + tag + " section");
        }
        if (length >= 0 && section.length() != length) {
            throw new IllegalArgumentException("ILX " + tag + " is " + section.length() + " bytes, expected " + length);
        }
        return section;
    }

    private static int check(int value, int bound, String what) {
        if (value < 0 || value >= bound) {
            throw new IllegalArgumentException("ILX " + what + " " + value + " out of range");
        }
        return value;
    }

    private int u8(int at) {
        return buffer.get(at) & 0xFF;
    }

    private int u16(int at) {
        return buffer.getShort(at) & 0xFFFF;
    }

    static String tag(int value) {
        return new String(new byte[] {(byte) value, (byte) (value >>> 8), (byte) (value >>> 16), (byte) (value >>> 24)},
                StandardCharsets.US_ASCII);
    }

    static int tag(String tag) {
        byte[] bytes = tag.getBytes(StandardCharsets.US_ASCII);
        return (bytes[0] & 0xFF) | (bytes[1] & 0xFF) << 8 | (bytes[2] & 0xFF) << 16 | (bytes[3] & 0xFF) << 24;
    }
}
