package musegadget.pairing;

/** Pairing session state, mirroring Go's pairing.State. */
public enum State {
    IDLE("idle"),
    WAIT_CLIENT_FINISHED("wait_client_finished"),
    READY("ready"),
    PROVISIONING("provisioning");

    private final String wire;

    State(String wire) {
        this.wire = wire;
    }

    /** Wire representation, identical to Go's State.String(). */
    public String wireName() {
        return wire;
    }

    @Override
    public String toString() {
        return wire;
    }
}
