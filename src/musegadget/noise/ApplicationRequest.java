package musegadget.noise;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/** The head of a request stream (Go: ApplicationRequest). */
public class ApplicationRequest {
    public String verb;
    public String path;
    public List<Header> headers;
    public byte[] body;
    public boolean endBody;

    public ApplicationRequest() {
        this("", "", null, null, false);
    }

    public ApplicationRequest(String verb, String path, List<Header> headers, byte[] body, boolean endBody) {
        this.verb = verb;
        this.path = path;
        this.headers = headers == null ? new ArrayList<>() : new ArrayList<>(headers);
        this.body = body == null ? null : body.clone();
        this.endBody = endBody;
    }

    @Override
    public boolean equals(Object o) {
        if (!(o instanceof ApplicationRequest r)) {
            return false;
        }
        return Objects.equals(verb, r.verb) && Objects.equals(path, r.path)
                && Objects.equals(headers, r.headers) && Arrays.equals(body, r.body)
                && endBody == r.endBody;
    }

    @Override
    public int hashCode() {
        return Objects.hash(verb, path, headers, Arrays.hashCode(body), endBody);
    }

    @Override
    public String toString() {
        return "ApplicationRequest{verb=" + verb + ", path=" + path + ", headers=" + headers
                + ", body=" + Arrays.toString(body) + ", endBody=" + endBody + "}";
    }
}
