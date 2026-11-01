package musegadget.noise;

import java.util.Objects;

/**
 * One multiplexed frame; exactly one of the value fields is set, per kind
 * (Go: ServiceFrame).
 */
public class ServiceFrame {
    public static final String KIND_REQUEST = "request";
    public static final String KIND_RESPONSE = "response";
    public static final String KIND_BODY_CHUNK = "body_chunk";
    public static final String KIND_RESET = "reset";

    public long streamId;
    public String kind;
    public ApplicationRequest request;
    public ApplicationResponse response;
    public BodyChunk bodyChunk;
    public Reset reset;

    public ServiceFrame() {
        this.kind = "";
    }

    public ServiceFrame(long streamId, String kind) {
        this.streamId = streamId;
        this.kind = kind;
    }

    /** Builds a request ServiceFrame (Go: RequestFrame). */
    public static ServiceFrame request(long streamId, ApplicationRequest request) {
        ServiceFrame frame = new ServiceFrame(streamId, KIND_REQUEST);
        frame.request = request;
        return frame;
    }

    /** Builds a response ServiceFrame (Go: ResponseFrame). */
    public static ServiceFrame response(long streamId, ApplicationResponse response) {
        ServiceFrame frame = new ServiceFrame(streamId, KIND_RESPONSE);
        frame.response = response;
        return frame;
    }

    /** Builds a body_chunk ServiceFrame (Go: BodyChunkFrame). */
    public static ServiceFrame bodyChunk(long streamId, BodyChunk bodyChunk) {
        ServiceFrame frame = new ServiceFrame(streamId, KIND_BODY_CHUNK);
        frame.bodyChunk = bodyChunk;
        return frame;
    }

    /** Builds a reset ServiceFrame (Go: ResetFrame). */
    public static ServiceFrame reset(long streamId, Reset reset) {
        ServiceFrame frame = new ServiceFrame(streamId, KIND_RESET);
        frame.reset = reset;
        return frame;
    }

    @Override
    public boolean equals(Object o) {
        if (!(o instanceof ServiceFrame f)) {
            return false;
        }
        return streamId == f.streamId && Objects.equals(kind, f.kind)
                && Objects.equals(request, f.request) && Objects.equals(response, f.response)
                && Objects.equals(bodyChunk, f.bodyChunk) && Objects.equals(reset, f.reset);
    }

    @Override
    public int hashCode() {
        return Objects.hash(streamId, kind, request, response, bodyChunk, reset);
    }

    @Override
    public String toString() {
        return "ServiceFrame{streamId=" + streamId + ", kind=" + kind + ", request=" + request
                + ", response=" + response + ", bodyChunk=" + bodyChunk + ", reset=" + reset + "}";
    }
}
