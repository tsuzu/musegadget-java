package musegadget.noise;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import musegadget.MuseGadgetException;

/**
 * Chunked framing inside one Noise transport message, mirroring the Go
 * framing.go: oversized service envelopes are split into
 * NoiseTransportFrames of at most 65489 payload bytes and reassembled by
 * the peer's {@link NoiseFrameDecoder}.
 */
public final class Framing {
    public static final int MAX_CHUNK_PAYLOAD = 65489;
    public static final int MAX_PENDING_ASSEMBLIES = 16;
    public static final int MAX_TOTAL_CHUNKS = 256;
    public static final int MAX_ASSEMBLY_BYTES = 16 * 1024 * 1024;
    public static final long ASSEMBLY_TTL_MILLIS = 60_000L;

    private static final SecureRandom RANDOM = new SecureRandom();

    private Framing() {
    }

    /** Encodes one frame, omitting zero-valued fields (Go: EncodeNoiseFrame). */
    public static byte[] encodeNoiseFrame(NoiseTransportFrame frame) {
        Proto.Writer w = new Proto.Writer();
        if (frame.chunkId != 0) {
            w.int64Field(1, frame.chunkId);
        }
        if (frame.chunkIndex != 0) {
            w.uint32Field(2, frame.chunkIndex);
        }
        if (frame.totalChunks != 0) {
            w.uint32Field(3, frame.totalChunks);
        }
        if (frame.payload != null && frame.payload.length > 0) {
            w.bytesField(4, frame.payload);
        }
        return w.toByteArray();
    }

    /** Decodes one frame; totalChunks defaults to 1 when the field is absent. */
    public static NoiseTransportFrame decodeNoiseFrame(byte[] data) {
        NoiseTransportFrame frame = new NoiseTransportFrame();
        frame.totalChunks = 1;
        Proto.Reader r = new Proto.Reader(data);
        while (!r.done()) {
            Proto.Key k = r.readKey();
            switch (k.fieldNumber) {
                case 1 -> frame.chunkId = Proto.decodeInt64(
                        r.readVarintField("NoiseTransportFrame.chunk_id", k.wireType));
                case 2 -> frame.chunkIndex = Proto.decodeUint32(
                        r.readVarintField("NoiseTransportFrame.chunk_index", k.wireType));
                case 3 -> frame.totalChunks = Proto.decodeUint32(
                        r.readVarintField("NoiseTransportFrame.total_chunks", k.wireType));
                case 4 -> frame.payload = r.readBytesField("NoiseTransportFrame.payload", k.wireType);
                default -> r.skipField(k.wireType);
            }
        }
        return frame;
    }

    static long randomInt64() {
        byte[] buf = new byte[8];
        RANDOM.nextBytes(buf);
        long v = 0;
        for (int i = 7; i >= 0; i--) {
            v = (v << 8) | (buf[i] & 0xFFL);
        }
        return v;
    }

    /**
     * Splits data into frames sharing one chunk id (random when chunkId is
     * null), exactly as the reference does (Go: EncodeNoiseFrames).
     */
    public static List<byte[]> encodeNoiseFrames(byte[] data, Long chunkId) {
        long id = chunkId != null ? chunkId : randomInt64();
        int total = (data.length + MAX_CHUNK_PAYLOAD - 1) / MAX_CHUNK_PAYLOAD;
        if (total < 1) {
            total = 1;
        }
        if (total > MAX_TOTAL_CHUNKS) {
            throw new MuseGadgetException("payload too large for noise framing");
        }
        List<byte[]> frames = new ArrayList<>(total);
        if (data.length == 0) {
            frames.add(encodeNoiseFrame(new NoiseTransportFrame(id, 0, 1, null)));
            return frames;
        }
        for (int index = 0; index < total; index++) {
            int start = index * MAX_CHUNK_PAYLOAD;
            int end = Math.min(start + MAX_CHUNK_PAYLOAD, data.length);
            frames.add(encodeNoiseFrame(new NoiseTransportFrame(
                    id, index, total, Arrays.copyOfRange(data, start, end))));
        }
        return frames;
    }
}
