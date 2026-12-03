package instructive.recording;

import java.io.Closeable;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Writes a recording in the format specified in {@code REPORT_FORMAT.md}: the magic and
 * version, a HEADER, a DICTIONARY of every string the methods use, then one CHUNK per
 * window. Each method's machine code is written only in its first record that has it;
 * later records of the same compilation (compile id and address) leave it out, and
 * {@link RecordingReader} restores it.
 *
 * <p>An open writer ({@link #open}) writes each window into a memory-mapped file as it is
 * given, so only the dictionary and the compilations whose code has been written stay on
 * the heap. The dictionary comes first in the file but grows with every window, so the
 * chunks are written from the start of the file, and {@link #close()} moves them up to
 * make room for the header and dictionary, writes those, and truncates the file to its
 * length. Until then the file isn't a readable recording.
 */
public final class RecordingWriter implements Closeable {
    /** How much of the file is mapped at first; the mapping doubles when full. */
    static final int INITIAL_CAPACITY = 4 << 20;

    // The largest single mapping, and so the largest recording.
    private static final long MAX_CAPACITY = Integer.MAX_VALUE;

    // Chunks are moved this many bytes at a time when closing.
    private static final int MOVE_BLOCK = 64 << 10;

    private final Environment environment;
    private final FileChannel channel;
    private final Chunks chunks;
    private final Encoder encoded = new Encoder();
    private MappedByteBuffer mapped;
    private int position;
    private boolean closed;

    private RecordingWriter(Environment environment, FileChannel channel, int capacity) throws IOException {
        this.environment = environment;
        this.channel = channel;
        this.chunks = new Chunks(environment.instructionSizeShift());
        this.mapped = channel.map(FileChannel.MapMode.READ_WRITE, 0, capacity);
    }

    /**
     * Creates or replaces {@code file} and maps it, ready for windows. Close the writer to
     * finish the recording.
     */
    public static RecordingWriter open(Path file, Environment environment) throws IOException {
        return open(file, environment, INITIAL_CAPACITY, true);
    }

    /**
     * Creates {@code file}, which mustn't exist, and maps it, ready for windows. Close the
     * writer to finish the recording.
     *
     * @throws java.nio.file.FileAlreadyExistsException if {@code file} exists; it is left
     *     as it is
     */
    public static RecordingWriter create(Path file, Environment environment) throws IOException {
        return open(file, environment, INITIAL_CAPACITY, false);
    }

    static RecordingWriter open(Path file, Environment environment, int initialCapacity) throws IOException {
        return open(file, environment, initialCapacity, true);
    }

    private static RecordingWriter open(Path file, Environment environment, int initialCapacity, boolean replace)
            throws IOException {
        FileChannel channel = replace
                ? FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
                        StandardOpenOption.READ, StandardOpenOption.WRITE)
                : FileChannel.open(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.READ,
                        StandardOpenOption.WRITE);
        try {
            return new RecordingWriter(environment, channel, initialCapacity);
        } catch (IOException | RuntimeException e) {
            channel.close();
            throw e;
        }
    }

    /**
     * Appends {@code window} as a chunk.
     *
     * @throws IllegalArgumentException if a counter offset isn't a multiple of the
     *     instruction size, or a string contains U+0000; nothing is written
     * @throws IOException if the file couldn't grow, or the recording would pass 2 GiB
     */
    public synchronized void write(Window window) throws IOException {
        if (closed) {
            throw new IOException("the recording is closed");
        }
        encoded.reset();
        chunks.encode(window, encoded);
        put(encoded.bytes(), encoded.size());
    }

    /**
     * Finishes the recording: writes the header and dictionary before the chunks and
     * truncates the file to its length. Does nothing if already closed.
     */
    @Override
    public synchronized void close() throws IOException {
        if (closed) {
            return;
        }
        closed = true;
        try {
            Encoder prefix = new Encoder();
            chunks.prefix(environment, prefix);
            int length = prefix.size();
            ensure(length);
            // Move the chunks up from the end, a block at a time, so nothing is overwritten
            // before it has been moved.
            byte[] block = new byte[MOVE_BLOCK];
            for (int end = position; end > 0; ) {
                int size = Math.min(MOVE_BLOCK, end);
                int from = end - size;
                mapped.get(from, block, 0, size);
                mapped.put(from + length, block, 0, size);
                end = from;
            }
            mapped.put(0, prefix.bytes(), 0, length);
            position += length;
            mapped.force();
            // Unmapped when collected; nothing reads past the end once truncated.
            mapped = null;
            channel.truncate(position);
        } finally {
            channel.close();
        }
    }

    private void put(byte[] bytes, int length) throws IOException {
        ensure(length);
        mapped.put(position, bytes, 0, length);
        position += length;
    }

    // Grows the mapping to hold `length` more bytes.
    private void ensure(int length) throws IOException {
        long needed = (long) position + length;
        if (needed <= mapped.capacity()) {
            return;
        }
        if (needed > MAX_CAPACITY) {
            throw new IOException("the recording would pass " + MAX_CAPACITY + " bytes");
        }
        long capacity = Math.min(MAX_CAPACITY, Math.max(needed, 2L * mapped.capacity()));
        mapped = channel.map(FileChannel.MapMode.READ_WRITE, 0, capacity);
    }

    /** Writes {@code recording} to {@code file}, replacing it, through a mapping. */
    public static void write(Recording recording, Path file) throws IOException {
        try (RecordingWriter writer = open(file, recording.environment())) {
            for (Window window : recording.windows()) {
                writer.write(window);
            }
        }
    }

    /**
     * Writes {@code recording} to {@code out}, which is left open. The same bytes as
     * {@link #write(Recording, Path)}, encoded on the heap.
     *
     * @throws IllegalArgumentException if a counter offset isn't a multiple of the
     *     instruction size, or a string contains U+0000
     */
    public static void write(Recording recording, OutputStream out) throws IOException {
        Chunks chunks = new Chunks(recording.environment().instructionSizeShift());
        Encoder body = new Encoder();
        for (Window window : recording.windows()) {
            chunks.encode(window, body);
        }
        Encoder prefix = new Encoder();
        chunks.prefix(recording.environment(), prefix);
        prefix.writeTo(out);
        body.writeTo(out);
        out.flush();
    }

    /**
     * Encodes chunks, assigning dictionary codes (dense from 0, in the order strings are
     * first met) and remembering which compilations' code has been written, then the
     * magic, version, header and dictionary that go before them.
     */
    private static final class Chunks {
        private final int shift;
        private final Map<String, Integer> dictionary = new LinkedHashMap<>();
        private final Set<CompilationKey> codeWritten = new HashSet<>();
        private final Encoder payload = new Encoder();

        Chunks(int shift) {
            this.shift = shift;
        }

        // Appends one CHUNK section to `out`. Codes are assigned only once the whole chunk
        // has encoded, so a window that fails leaves no trace.
        void encode(Window window, Encoder out) {
            Map<String, Integer> codes = new LinkedHashMap<>(dictionary);
            Set<CompilationKey> written = new HashSet<>(codeWritten);
            payload.reset();
            payload.writeUnsigned(window.startNanos(), "window start");
            payload.writeUnsigned(window.endNanos(), "window end");
            payload.writeVarint(window.compiled());
            payload.writeVarint(window.interpreted());
            payload.writeVarint(window.stub());
            payload.writeVarint(window.nativeCode());
            payload.writeVarint(window.unknown());
            payload.writeVarint(window.methods().size());
            for (MethodRecord method : window.methods()) {
                writeMethod(method, codes, written);
            }
            dictionary.putAll(codes);
            codeWritten.addAll(written);
            section(RecordingFormat.CHUNK, payload, out);
        }

        void prefix(Environment environment, Encoder out) {
            out.writeBytes(RecordingFormat.MAGIC);
            out.writeVarint(RecordingFormat.MAJOR_VERSION);
            out.writeVarint(RecordingFormat.MINOR_VERSION);
            payload.reset();
            writeHeader(environment, payload);
            section(RecordingFormat.HEADER, payload, out);
            payload.reset();
            payload.writeVarint(dictionary.size());
            // The map iterates in insertion order, which is code order.
            for (String string : dictionary.keySet()) {
                payload.writeString(string);
            }
            section(RecordingFormat.DICTIONARY, payload, out);
        }

        // Strings are written when closing, so they are checked here, while the window can
        // still be refused.
        private static int code(Map<String, Integer> codes, String string) {
            if (string.indexOf('\0') >= 0) {
                throw new IllegalArgumentException("strings can't contain U+0000: " + string.replace('\0', '?'));
            }
            return codes.computeIfAbsent(string, unused -> codes.size());
        }

        private void writeMethod(MethodRecord method, Map<String, Integer> codes, Set<CompilationKey> written) {
            Encoder out = payload;
            out.writeVarint(method.profileLength());
            out.writeVarint(method.codeBegin());
            out.writeVarint(method.count());
            out.writeZigzag(method.compileId());
            out.writeVarint(method.headerOffset());
            out.writeVarint(method.codeSize());
            out.writeZigzag(method.compLevel());
            out.writeVarint(code(codes, method.classSignature()));
            out.writeVarint(code(codes, method.methodName()));
            out.writeVarint(code(codes, method.methodSignature()));

            boolean writeCode = method.code() != null
                    && written.add(new CompilationKey(method.codeBegin(), method.compileId()));
            int flags = (method.missingCounts() ? RecordingFormat.MISSING_COUNTS : 0)
                    | (writeCode ? RecordingFormat.CODE_FOLLOWS : 0);
            out.writeVarint(flags);

            int[] offsets = method.pcOffsets();
            int[] counts = method.counts();
            int misaligned = (1 << shift) - 1;
            out.writeVarint(offsets.length);
            int previous = 0;
            for (int i = 0; i < offsets.length; i++) {
                if ((offsets[i] & misaligned) != 0) {
                    throw new IllegalArgumentException("PC offset " + offsets[i] + " in " + method.name()
                            + " isn't a multiple of the instruction size, " + (1 << shift));
                }
                out.writeVarint((offsets[i] - previous) >>> shift);
                out.writeVarint(counts[i]);
                previous = offsets[i];
            }
            if (writeCode) {
                out.writeBytes(method.code());
            }
        }
    }

    private static void section(int type, Encoder payload, Encoder out) {
        out.writeByte(type);
        out.writeVarint(payload.size());
        out.writeBytes(payload.bytes(), 0, payload.size());
    }

    private static void writeHeader(Environment environment, Encoder out) {
        out.writeUnsigned(environment.createdNanos(), "created");
        out.writeString(environment.osName());
        out.writeString(environment.osVersion());
        out.writeString(environment.osArch());
        out.writeString(environment.libc());
        out.writeUnsigned(environment.cpuCount(), "cpu count");
        out.writeString(environment.vmName());
        out.writeString(environment.vmVendor());
        out.writeString(environment.vmVersion());
        out.writeUnsigned(environment.javaFeatureVersion(), "java feature version");
        out.writeString(environment.gc());
        out.writeUnsigned(environment.maxHeap(), "max heap");
        out.writeVarint(environment.instructionSizeShift());
        out.writeVarint(environment.flags().size());
        for (Environment.VmFlag flag : environment.flags()) {
            out.writeString(flag.name());
            out.writeString(flag.value());
        }
    }

    private record CompilationKey(long codeBegin, int compileId) {}
}
