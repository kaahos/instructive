package instructive.recording;

import java.nio.charset.StandardCharsets;

/** Reads the format's encodings from one section's payload. */
final class Decoder {
    private final byte[] bytes;
    private final String section;
    private int position;

    Decoder(byte[] bytes, String section) {
        this.bytes = bytes;
        this.section = section;
    }

    boolean hasRemaining() {
        return position < bytes.length;
    }

    /** Fails unless the whole payload has been read. */
    void finish() throws RecordingFormatException {
        if (hasRemaining()) {
            throw error((bytes.length - position) + " unread bytes at the end");
        }
    }

    RecordingFormatException error(String message) {
        return new RecordingFormatException(section + ": " + message);
    }

    int readByte() throws RecordingFormatException {
        if (position >= bytes.length) {
            throw error("runs past its end");
        }
        return bytes[position++] & 0xFF;
    }

    byte[] readBytes(int length) throws RecordingFormatException {
        if (length > bytes.length - position) {
            throw error(length + " bytes run past its end");
        }
        byte[] value = new byte[length];
        System.arraycopy(bytes, position, value, 0, length);
        position += length;
        return value;
    }

    long readVarint() throws RecordingFormatException {
        long value = 0;
        for (int shift = 0; shift < 64; shift += 7) {
            int b = readByte();
            value |= (long) (b & 0x7F) << shift;
            if ((b & 0x80) == 0) {
                return value;
            }
        }
        throw error("varint longer than 10 bytes");
    }

    long readZigzag() throws RecordingFormatException {
        long value = readVarint();
        return (value >>> 1) ^ -(value & 1);
    }

    /** An unsigned varint that must fit in an int. */
    int readInt(String field) throws RecordingFormatException {
        long value = readVarint();
        if (value < 0 || value > Integer.MAX_VALUE) {
            throw error(field + " out of range: " + Long.toUnsignedString(value));
        }
        return (int) value;
    }

    /** An unsigned varint that must fit in a non-negative long. */
    long readLong(String field) throws RecordingFormatException {
        long value = readVarint();
        if (value < 0) {
            throw error(field + " out of range: " + Long.toUnsignedString(value));
        }
        return value;
    }

    /** A zigzag varint that must fit in an int. */
    int readSignedInt(String field) throws RecordingFormatException {
        long value = readZigzag();
        if (value < Integer.MIN_VALUE || value > Integer.MAX_VALUE) {
            throw error(field + " out of range: " + value);
        }
        return (int) value;
    }

    /** Null-terminated UTF-8. */
    String readString() throws RecordingFormatException {
        int start = position;
        while (position < bytes.length && bytes[position] != 0) {
            position++;
        }
        if (position >= bytes.length) {
            throw error("string without a terminator");
        }
        String value = new String(bytes, start, position - start, StandardCharsets.UTF_8);
        position++;
        return value;
    }
}
