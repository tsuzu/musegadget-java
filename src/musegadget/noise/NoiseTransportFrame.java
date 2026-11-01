package musegadget.noise;

import java.util.Arrays;

/** One chunk of a (possibly split) service envelope (Go: NoiseTransportFrame). */
public class NoiseTransportFrame {
    public long chunkId;
    /** uint32 on the wire, kept in a long. */
    public long chunkIndex;
    /** uint32 on the wire, kept in a long. The decoder defaults this to 1 when absent. */
    public long totalChunks;
    public byte[] payload;

    public NoiseTransportFrame() {
        this(0, 0, 0, null);
    }

    public NoiseTransportFrame(long chunkId, long chunkIndex, long totalChunks, byte[] payload) {
        this.chunkId = chunkId;
        this.chunkIndex = chunkIndex;
        this.totalChunks = totalChunks;
        this.payload = payload == null ? null : payload.clone();
    }

    @Override
    public boolean equals(Object o) {
        if (!(o instanceof NoiseTransportFrame f)) {
            return false;
        }
        return chunkId == f.chunkId && chunkIndex == f.chunkIndex
                && totalChunks == f.totalChunks && Arrays.equals(payload, f.payload);
    }

    @Override
    public int hashCode() {
        int h = Long.hashCode(chunkId);
        h = 31 * h + Long.hashCode(chunkIndex);
        h = 31 * h + Long.hashCode(totalChunks);
        h = 31 * h + Arrays.hashCode(payload);
        return h;
    }

    @Override
    public String toString() {
        return "NoiseTransportFrame{chunkId=" + chunkId + ", chunkIndex=" + chunkIndex
                + ", totalChunks=" + totalChunks + ", payload=" + Arrays.toString(payload) + "}";
    }
}
