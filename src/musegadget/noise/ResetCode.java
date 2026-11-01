package musegadget.noise;

/** Why a stream was reset (Go: ResetCode). */
public enum ResetCode {
    UNSPECIFIED(0),
    CANCELLED(1),
    TIMEOUT(2),
    PROTOCOL_ERROR(3),
    REFUSED_STREAM(4),
    INTERNAL_ERROR(5),
    SERVICE_UNAVAILABLE(6);

    private final int value;

    ResetCode(int value) {
        this.value = value;
    }

    public int value() {
        return value;
    }

    /** Validates a wire value as a reset code (Go: coerceResetCode). */
    public static ResetCode fromValue(int value) {
        if (value >= 0 && value <= 6) {
            return values()[value];
        }
        throw new ProtoError("unknown reset code");
    }
}
