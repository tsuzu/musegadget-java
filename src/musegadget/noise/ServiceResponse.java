package musegadget.noise;

import java.util.Arrays;

/** Wraps a frame coming back from a service (Go: ServiceResponse). */
public class ServiceResponse {
    public byte[] payload;

    public ServiceResponse() {
        this(null);
    }

    public ServiceResponse(byte[] payload) {
        this.payload = payload == null ? null : payload.clone();
    }

    @Override
    public boolean equals(Object o) {
        if (!(o instanceof ServiceResponse r)) {
            return false;
        }
        return Arrays.equals(payload, r.payload);
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(payload);
    }

    @Override
    public String toString() {
        return "ServiceResponse{payload=" + Arrays.toString(payload) + "}";
    }
}
