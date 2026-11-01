package musegadget.noise;

import java.util.Arrays;
import java.util.Objects;

/** Wraps a frame for a service (Go: ServiceRequest). */
public class ServiceRequest {
    public ServiceType service;
    public byte[] payload;

    public ServiceRequest() {
        this(ServiceType.DAEMON, null);
    }

    public ServiceRequest(ServiceType service, byte[] payload) {
        this.service = service;
        this.payload = payload == null ? null : payload.clone();
    }

    @Override
    public boolean equals(Object o) {
        if (!(o instanceof ServiceRequest r)) {
            return false;
        }
        return service == r.service && Arrays.equals(payload, r.payload);
    }

    @Override
    public int hashCode() {
        return Objects.hash(service, Arrays.hashCode(payload));
    }

    @Override
    public String toString() {
        return "ServiceRequest{service=" + service + ", payload=" + Arrays.toString(payload) + "}";
    }
}
