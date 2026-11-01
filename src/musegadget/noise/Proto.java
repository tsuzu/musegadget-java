package musegadget.noise;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Protobuf-style wire encoding, mirroring the Go proto.go (which mirrors
 * musegadget.noise._proto): the subset of the protobuf binary format the
 * Noise envelope uses, with the reference's strict field-number and varint
 * validation. All failures raise {@link ProtoError}.
 *
 * <p>Varints are carried in Java {@code long}s as raw 64-bit patterns, so a
 * wire value of 0xFFFFFFFFFFFFFFFD comes back as the long {@code -3}, exactly
 * matching Go's uint64/int64 reinterpretation.
 */
public final class Proto {
    public static final int WIRE_VARINT = 0;
    public static final int WIRE_FIXED64 = 1;
    public static final int WIRE_DELIMITED = 2;
    public static final int WIRE_FIXED32 = 5;

    public static final int MAX_FIELD_NUMBER = (1 << 29) - 1;
    public static final int FIRST_RESERVED_FIELD_NUMBER = 19000;
    public static final int LAST_RESERVED_FIELD_NUMBER = 19999;

    private Proto() {
    }

    public static boolean validFieldNumber(int n) {
        return n != 0 && n <= MAX_FIELD_NUMBER
                && !(FIRST_RESERVED_FIELD_NUMBER <= n && n <= LAST_RESERVED_FIELD_NUMBER);
    }

    public static boolean validWireType(int wt) {
        return wt == WIRE_VARINT || wt == WIRE_FIXED64 || wt == WIRE_DELIMITED || wt == WIRE_FIXED32;
    }

    /** Encodes one bare unsigned varint (Go: appendVarint). */
    public static byte[] encodeVarint(long value) {
        return new Writer().writeVarint(value).toByteArray();
    }

    /** Reinterprets a wire varint as a two's-complement int64 (identity on long bits). */
    public static long decodeInt64(long value) {
        return value;
    }

    /** Validates and converts a wire varint to int32. */
    public static int decodeInt32(long value) {
        if (value < -(1L << 31) || value > (1L << 31) - 1) {
            throw new ProtoError("int32 value out of range");
        }
        return (int) value;
    }

    /** Validates and converts a wire varint to uint32 (returned as a long in [0, 2^32)). */
    public static long decodeUint32(long value) {
        if (value < 0 || value > 0xFFFFFFFFL) {
            throw new ProtoError("uint32 value out of range");
        }
        return value;
    }

    /** Decodes raw bytes as a strictly valid UTF-8 string. */
    public static String decodeString(byte[] raw) {
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            return decoder.decode(ByteBuffer.wrap(raw)).toString();
        } catch (CharacterCodingException e) {
            throw new ProtoError("invalid utf-8 string");
        }
    }

    /** Accumulates one message's fields (Go: the append* helpers). */
    public static final class Writer {
        private final ByteArrayOutputStream buf = new ByteArrayOutputStream();

        public Writer writeVarint(long value) {
            long v = value;
            while (true) {
                int byteVal = (int) (v & 0x7F);
                v >>>= 7;
                if (v != 0) {
                    buf.write(byteVal | 0x80);
                } else {
                    buf.write(byteVal);
                    return this;
                }
            }
        }

        public Writer writeKey(int fieldNumber, int wireType) {
            if (!validFieldNumber(fieldNumber)) {
                throw new ProtoError("invalid field number");
            }
            if (!validWireType(wireType)) {
                throw new ProtoError("invalid wire type");
            }
            return writeVarint(((long) fieldNumber << 3) | wireType);
        }

        public Writer varintField(int fieldNumber, long value) {
            writeKey(fieldNumber, WIRE_VARINT);
            return writeVarint(value);
        }

        public Writer int64Field(int fieldNumber, long value) {
            return varintField(fieldNumber, value);
        }

        public Writer int32Field(int fieldNumber, int value) {
            return varintField(fieldNumber, (long) value);
        }

        public Writer uint32Field(int fieldNumber, long value) {
            return varintField(fieldNumber, value & 0xFFFFFFFFL);
        }

        public Writer boolField(int fieldNumber, boolean value) {
            return varintField(fieldNumber, value ? 1 : 0);
        }

        public Writer delimitedField(int fieldNumber, byte[] payload) {
            writeKey(fieldNumber, WIRE_DELIMITED);
            writeVarint(payload.length);
            buf.write(payload, 0, payload.length);
            return this;
        }

        public Writer stringField(int fieldNumber, String value) {
            return delimitedField(fieldNumber, value.getBytes(StandardCharsets.UTF_8));
        }

        public Writer bytesField(int fieldNumber, byte[] value) {
            return delimitedField(fieldNumber, value);
        }

        public byte[] toByteArray() {
            return buf.toByteArray();
        }
    }

    /** A field key read from a message. */
    public static final class Key {
        public final int fieldNumber;
        public final int wireType;

        public Key(int fieldNumber, int wireType) {
            this.fieldNumber = fieldNumber;
            this.wireType = wireType;
        }
    }

    /** Walks one message's fields (Go: protoReader). */
    public static final class Reader {
        private final byte[] data;
        private int off;

        public Reader(byte[] data) {
            this.data = data;
        }

        public boolean done() {
            return off >= data.length;
        }

        public long readVarint() {
            long value = 0;
            int shift = 0;
            for (int i = 0; i < 10; i++) {
                if (off >= data.length) {
                    throw new ProtoError("truncated varint");
                }
                int b = data[off++] & 0xFF;
                if (i == 9 && (b & 0xFE) != 0) {
                    throw new ProtoError("malformed varint");
                }
                value |= (long) (b & 0x7F) << shift;
                if ((b & 0x80) == 0) {
                    return value;
                }
                shift += 7;
            }
            throw new ProtoError("malformed varint");
        }

        public Key readKey() {
            long key = readVarint();
            long fieldNumber = key >>> 3;
            int wireType = (int) (key & 0x07);
            if (fieldNumber < 1 || fieldNumber > MAX_FIELD_NUMBER
                    || (FIRST_RESERVED_FIELD_NUMBER <= fieldNumber
                            && fieldNumber <= LAST_RESERVED_FIELD_NUMBER)) {
                throw new ProtoError("invalid field number");
            }
            if (!validWireType(wireType)) {
                throw new ProtoError("invalid wire type");
            }
            return new Key((int) fieldNumber, wireType);
        }

        public byte[] readDelimited() {
            long length = readVarint();
            if (length < 0 || length > (long) (data.length - off)) {
                throw new ProtoError("truncated delimited field");
            }
            byte[] out = Arrays.copyOfRange(data, off, off + (int) length);
            off += (int) length;
            return out;
        }

        public void skipField(int wireType) {
            switch (wireType) {
                case WIRE_VARINT -> readVarint();
                case WIRE_FIXED64 -> {
                    if (data.length - off < 8) {
                        throw new ProtoError("truncated fixed64 field");
                    }
                    off += 8;
                }
                case WIRE_DELIMITED -> readDelimited();
                case WIRE_FIXED32 -> {
                    if (data.length - off < 4) {
                        throw new ProtoError("truncated fixed32 field");
                    }
                    off += 4;
                }
                default -> throw new ProtoError("invalid wire type");
            }
        }

        /** Reads a delimited field as a UTF-8 string. */
        public String readStringField(String name, int wireType) {
            if (wireType != WIRE_DELIMITED) {
                throw new ProtoError(name + " wrong wire type");
            }
            return decodeString(readDelimited());
        }

        /** Reads a delimited field as bytes. */
        public byte[] readBytesField(String name, int wireType) {
            if (wireType != WIRE_DELIMITED) {
                throw new ProtoError(name + " wrong wire type");
            }
            return readDelimited();
        }

        /** Reads a varint field. */
        public long readVarintField(String name, int wireType) {
            if (wireType != WIRE_VARINT) {
                throw new ProtoError(name + " wrong wire type");
            }
            return readVarint();
        }
    }
}
