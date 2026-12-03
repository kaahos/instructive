package instructive.recording;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;

/**
 * Writes the format's encodings (varints, strings, raw bytes) at a position in a
 * {@link ByteBuffer}, with absolute puts, so the bytes go straight where they belong: into
 * a memory-mapped file, or a heap buffer. When the buffer is full a {@link Growth} supplies
 * a bigger one holding the same bytes, such as a larger mapping of the same file.
 */
final class Encoder {
    /** Bytes reserved for a section's length, filled in once the payload is written. */
    static final int SECTION_LENGTH_BYTES = 5;

    /** The largest section a 5-byte varint can describe. */
    static final long MAX_SECTION_LENGTH = (1L << (7 * SECTION_LENGTH_BYTES)) - 1;

    /** Supplies a buffer of at least {@code capacity} bytes, starting with {@code current}'s. */
    interface Growth {
        ByteBuffer grow(ByteBuffer current, long capacity) throws IOException;
    }

    private final Growth growth;
    private ByteBuffer buffer;
    private int position;

    Encoder(ByteBuffer buffer, Growth growth) {
        this.buffer = buffer;
        this.growth = growth;
    }

    /** An encoder into a heap buffer that doubles when full. */
    static Encoder onHeap(int capacity) {
        return new Encoder(ByteBuffer.allocate(capacity), (current, needed) -> {
            long grown = Math.max(needed, 2L * current.capacity());
            if (grown > Integer.MAX_VALUE) {
                throw new IOException("more than " + Integer.MAX_VALUE + " bytes");
            }
            ByteBuffer bigger = ByteBuffer.allocate((int) grown);
            bigger.put(0, current, 0, current.capacity());
            return bigger;
        });
    }

    /** Where the next byte goes. */
    int position() {
        return position;
    }

    /** Moves where the next byte goes, to rewrite or abandon what follows. */
    void position(int position) {
        this.position = position;
    }

    /** The buffer written to; replaced when it grows. */
    ByteBuffer buffer() {
        return buffer;
    }

    /** Writes the bytes before {@link #position()} to {@code out}. */
    void writeTo(OutputStream out) throws IOException {
        if (buffer.hasArray()) {
            out.write(buffer.array(), buffer.arrayOffset(), position);
        } else {
            byte[] block = new byte[Math.min(position, 64 << 10)];
            for (int at = 0; at < position; at += block.length) {
                int length = Math.min(block.length, position - at);
                buffer.get(at, block, 0, length);
                out.write(block, 0, length);
            }
        }
    }

    /** The bytes before {@link #position()}, copied. */
    byte[] toByteArray() {
        byte[] bytes = new byte[position];
        buffer.get(0, bytes);
        return bytes;
    }

    /**
     * Makes room for {@code length} more bytes.
     *
     * @throws UncheckedIOException if the buffer couldn't grow
     */
    void ensure(int length) {
        long needed = (long) position + length;
        if (needed > buffer.capacity()) {
            try {
                buffer = growth.grow(buffer, needed);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    void writeByte(int value) {
        ensure(1);
        buffer.put(position++, (byte) value);
    }

    void writeBytes(byte[] value) {
        writeBytes(value, 0, value.length);
    }

    void writeBytes(byte[] value, int offset, int length) {
        ensure(length);
        buffer.put(position, value, offset, length);
        position += length;
    }

    /** Unsigned LEB128: 7 bits a byte, low bits first, the high bit set on all but the last. */
    void writeVarint(long value) {
        ensure(10);
        while ((value & ~0x7FL) != 0) {
            buffer.put(position++, (byte) ((value & 0x7F) | 0x80));
            value >>>= 7;
        }
        buffer.put(position++, (byte) value);
    }

    /** A value that must not be negative, as an unsigned varint. */
    void writeUnsigned(long value, String field) {
        if (value < 0) {
            throw new IllegalArgumentException(field + " must not be negative: " + value);
        }
        writeVarint(value);
    }

    /** A signed value, zigzag-mapped so small magnitudes of either sign stay short. */
    void writeZigzag(long value) {
        writeVarint((value << 1) ^ (value >> 63));
    }

    /**
     * Null-terminated UTF-8, encoded straight into the buffer. Like
     * {@code String.getBytes(UTF_8)}, a surrogate without its pair becomes {@code ?}.
     */
    void writeString(String value) {
        int length = value.length();
        // At most 3 bytes a char (a pair's 4 bytes are 2 a char), and the terminator.
        ensure(3 * length + 1);
        ByteBuffer out = buffer;
        int at = position;
        for (int i = 0; i < length; i++) {
            char c = value.charAt(i);
            if (c == 0) {
                throw new IllegalArgumentException("strings can't contain U+0000: " + value.replace('\0', '?'));
            } else if (c < 0x80) {
                out.put(at++, (byte) c);
            } else if (c < 0x800) {
                out.put(at++, (byte) (0xC0 | (c >> 6)));
                out.put(at++, (byte) (0x80 | (c & 0x3F)));
            } else if (Character.isSurrogate(c)) {
                char low = i + 1 < length ? value.charAt(i + 1) : 0;
                if (Character.isHighSurrogate(c) && Character.isLowSurrogate(low)) {
                    int codePoint = Character.toCodePoint(c, low);
                    out.put(at++, (byte) (0xF0 | (codePoint >> 18)));
                    out.put(at++, (byte) (0x80 | ((codePoint >> 12) & 0x3F)));
                    out.put(at++, (byte) (0x80 | ((codePoint >> 6) & 0x3F)));
                    out.put(at++, (byte) (0x80 | (codePoint & 0x3F)));
                    i++;
                } else {
                    out.put(at++, (byte) '?');
                }
            } else {
                out.put(at++, (byte) (0xE0 | (c >> 12)));
                out.put(at++, (byte) (0x80 | ((c >> 6) & 0x3F)));
                out.put(at++, (byte) (0x80 | (c & 0x3F)));
            }
        }
        out.put(at++, (byte) 0);
        position = at;
    }

    /**
     * Starts a section: writes its type and reserves {@link #SECTION_LENGTH_BYTES} for its
     * length. Returns where the length goes, for {@link #endSection}.
     */
    int beginSection(int type) {
        writeByte(type);
        int lengthAt = position;
        ensure(SECTION_LENGTH_BYTES);
        position += SECTION_LENGTH_BYTES;
        return lengthAt;
    }

    /**
     * Ends the section begun with {@link #beginSection}: fills in its length, the bytes
     * since, as a varint padded to {@link #SECTION_LENGTH_BYTES} (continuation bits on all
     * but the last byte), which any LEB128 reader decodes.
     */
    void endSection(int lengthAt) {
        long length = position - (lengthAt + SECTION_LENGTH_BYTES);
        if (length > MAX_SECTION_LENGTH) {
            throw new IllegalStateException("section of " + length + " bytes");
        }
        for (int i = 0; i < SECTION_LENGTH_BYTES; i++) {
            int bits = (int) (length >>> (7 * i)) & 0x7F;
            buffer.put(lengthAt + i, (byte) (i < SECTION_LENGTH_BYTES - 1 ? bits | 0x80 : bits));
        }
    }
}
