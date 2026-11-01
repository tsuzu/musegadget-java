package musegadget.noise;

/**
 * One decoded inbound frame; exactly one of response, bodyChunk or reset is
 * set, per kind (Go: DecryptedFrame).
 */
public class DecryptedFrame {
    public String kind;
    public long streamId;
    public ApplicationResponse response;
    public BodyChunk bodyChunk;
    public Reset reset;

    public DecryptedFrame() {
    }

    public DecryptedFrame(String kind, long streamId, ApplicationResponse response,
                          BodyChunk bodyChunk, Reset reset) {
        this.kind = kind;
        this.streamId = streamId;
        this.response = response;
        this.bodyChunk = bodyChunk;
        this.reset = reset;
    }
}
