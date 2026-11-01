package musegadget.noise;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/** The head of a response stream (Go: ApplicationResponse). */
public class ApplicationResponse {
    public int status;
    public List<Header> headers;
    public byte[] body;
    public boolean endBody;

    public ApplicationResponse() {
        this(0, null, null, false);
    }

    public ApplicationResponse(int status, List<Header> headers, byte[] body, boolean endBody) {
        this.status = status;
        this.headers = headers == null ? new ArrayList<>() : new ArrayList<>(headers);
        this.body = body == null ? null : body.clone();
        this.endBody = endBody;
    }

    @Override
    public boolean equals(Object o) {
        if (!(o instanceof ApplicationResponse r)) {
            return false;
        }
        return status == r.status && Objects.equals(headers, r.headers)
                && Arrays.equals(body, r.body) && endBody == r.endBody;
    }

    @Override
    public int hashCode() {
        return Objects.hash(status, headers, Arrays.hashCode(body), endBody);
    }

    @Override
    public String toString() {
        return "ApplicationResponse{status=" + status + ", headers=" + headers
                + ", body=" + Arrays.toString(body) + ", endBody=" + endBody + "}";
    }
}
