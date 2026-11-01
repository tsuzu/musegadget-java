package musegadget.noise;

/** Selects the VM service a frame is addressed to (Go: ServiceType). */
public enum ServiceType {
    DAEMON(0),
    SENTINEL(1),
    VAULT(2),
    AUTHD(3);

    private final int value;

    ServiceType(int value) {
        this.value = value;
    }

    public int value() {
        return value;
    }

    /** Validates a wire value as a service type (Go: coerceServiceType). */
    public static ServiceType fromValue(int value) {
        return switch (value) {
            case 0 -> DAEMON;
            case 1 -> SENTINEL;
            case 2 -> VAULT;
            case 3 -> AUTHD;
            default -> throw new ProtoError("unknown service type");
        };
    }

    /** Resolves a service name ("daemon", "sentinel", "vault", "authd"). */
    public static ServiceType fromName(String name) {
        if (name != null) {
            switch (name) {
                case "daemon":
                    return DAEMON;
                case "sentinel":
                    return SENTINEL;
                case "vault":
                    return VAULT;
                case "authd":
                    return AUTHD;
                default:
                    break;
            }
        }
        throw new ProtocolError("unknown noise service: " + name);
    }

    /**
     * Accepts a ServiceType, its name, an integer value, or null (daemon),
     * as the reference transport does (Go: CoerceService).
     */
    public static ServiceType coerce(Object service) {
        if (service == null) {
            return DAEMON;
        }
        if (service instanceof ServiceType st) {
            return st;
        }
        if (service instanceof String s) {
            return fromName(s);
        }
        if (service instanceof Number n) {
            return fromValue(n.intValue());
        }
        throw new ProtocolError("unknown noise service: " + service);
    }
}
