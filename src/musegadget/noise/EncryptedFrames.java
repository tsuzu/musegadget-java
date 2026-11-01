package musegadget.noise;

import java.util.List;

/** One request's worth of encrypted transport frames (Go: EncryptedFrames). */
public class EncryptedFrames {
    public long streamId;
    public List<byte[]> frames;

    public EncryptedFrames() {
    }

    public EncryptedFrames(long streamId, List<byte[]> frames) {
        this.streamId = streamId;
        this.frames = frames;
    }
}
