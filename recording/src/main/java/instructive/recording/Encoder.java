package instructive.recording;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** A growable buffer of varints, strings and raw bytes, the format's encodings. */
final class Encoder {
    private byte[] bytes = new byte[256];
    private int size;

    byte[] bytes() {
        return bytes;
    }

    int size() {
        return size;
    }

    void reset() {
        size = 0;
    }

    void writeTo(OutputStream out) throws IOException {
        out.write(bytes, 0, size);
    }

    private void ensure(int extra) {
        if (size + extra > bytes.length) {
            bytes = Arrays.copyOf(bytes, Math.max(bytes.length * 2, size + extra));
        }
    }

    void writeByte(int value) {
        ensure(1);
        bytes[size++] = (byte) value;
    }

    void writeBytes(byte[] value) {
        writeBytes(value, 0, value.length);
    }

    void writeBytes(byte[] value, int offset, int length) {
        ensure(length);
        System.arraycopy(value, offset, bytes, size, length);
        size += length;
    }

    /** Unsigned LEB128: 7 bits a byte, low bits first, the high bit set on all but the last. */
    void writeVarint(long value) {
        ensure(10);
        while ((value & ~0x7FL) != 0) {
            bytes[size++] = (byte) ((value & 0x7F) | 0x80);
            value >>>= 7;
        }
        bytes[size++] = (byte) value;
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

    /** Null-terminated UTF-8. */
    void writeString(String value) {
        if (value.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("strings can't contain U+0000: " + value.replace('\0', '?'));
        }
        writeBytes(value.getBytes(StandardCharsets.UTF_8));
        writeByte(0);
    }
}
