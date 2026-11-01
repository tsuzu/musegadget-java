package musegadget.noise;

import java.io.ByteArrayOutputStream;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.function.LongSupplier;

import musegadget.MuseGadgetException;

/**
 * Reassembles chunked envelopes (Go: NoiseFrameDecoder). Any error poisons
 * it: every later decode fails too.
 */
public final class NoiseFrameDecoder {
    private static final class Assembly {
        final Map<Long, byte[]> chunks = new HashMap<>();
        final long total;
        long totalBytes;
        final long createdAtMillis;

        Assembly(long total, long createdAtMillis) {
            this.total = total;
            this.createdAtMillis = createdAtMillis;
        }
    }

    private final Map<Long, Assembly> pending = new HashMap<>();
    private boolean poisoned;
    private final LongSupplier nowMillis;

    public NoiseFrameDecoder() {
        this(System::currentTimeMillis);
    }

    public NoiseFrameDecoder(LongSupplier nowMillis) {
        this.nowMillis = nowMillis;
    }

    public boolean poisoned() {
        return poisoned;
    }

    /**
     * Feeds one frame; returns the payload when an envelope is complete,
     * null while chunks are outstanding, and throws for any malformed input.
     */
    public byte[] decode(byte[] frameBytes) {
        if (poisoned) {
            throw new MuseGadgetException("NoiseFrameDecoder: poisoned after prior failure");
        }
        try {
            return doDecode(frameBytes);
        } catch (RuntimeException e) {
            poisoned = true;
            throw e;
        }
    }

    private byte[] doDecode(byte[] frameBytes) {
        NoiseTransportFrame frame = Framing.decodeNoiseFrame(frameBytes);
        if (frame.totalChunks < 1 || frame.totalChunks > Framing.MAX_TOTAL_CHUNKS) {
            throw new MuseGadgetException("invalid totalChunks");
        }
        if (frame.chunkIndex >= frame.totalChunks) {
            throw new MuseGadgetException("chunkIndex out of range");
        }
        int payloadLen = frame.payload == null ? 0 : frame.payload.length;
        if (payloadLen > Framing.MAX_CHUNK_PAYLOAD) {
            throw new MuseGadgetException("payload too large for noise frame");
        }
        evictExpired();
        Assembly a = pending.get(frame.chunkId);
        if (a == null) {
            if (pending.size() >= Framing.MAX_PENDING_ASSEMBLIES) {
                throw new MuseGadgetException("too many pending noise frame assemblies");
            }
            a = new Assembly(frame.totalChunks, nowMillis.getAsLong());
            pending.put(frame.chunkId, a);
        }
        if (a.total != frame.totalChunks) {
            pending.remove(frame.chunkId);
            throw new MuseGadgetException("inconsistent totalChunks for chunkId");
        }
        if (a.chunks.containsKey(frame.chunkIndex)) {
            pending.remove(frame.chunkId);
            throw new MuseGadgetException("duplicate chunkIndex");
        }
        a.totalBytes += payloadLen;
        if (a.totalBytes > Framing.MAX_ASSEMBLY_BYTES) {
            pending.remove(frame.chunkId);
            throw new MuseGadgetException("assembly exceeded byte budget");
        }
        a.chunks.put(frame.chunkIndex, frame.payload);
        if (a.chunks.size() < a.total) {
            return null;
        }
        pending.remove(frame.chunkId);
        if (a.total == 1) {
            return a.chunks.get(0L);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (long i = 0; i < a.total; i++) {
            byte[] part = a.chunks.get(i);
            if (part != null) {
                out.write(part, 0, part.length);
            }
        }
        return out.toByteArray();
    }

    private void evictExpired() {
        long now = nowMillis.getAsLong();
        Iterator<Map.Entry<Long, Assembly>> it = pending.entrySet().iterator();
        while (it.hasNext()) {
            if (now - it.next().getValue().createdAtMillis > Framing.ASSEMBLY_TTL_MILLIS) {
                it.remove();
            }
        }
    }
}
