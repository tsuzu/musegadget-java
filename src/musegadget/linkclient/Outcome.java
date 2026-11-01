package musegadget.linkclient;

/** How a session ended. Mirrors linkclient.Outcome in the Go port. */
public enum Outcome {
    /** Connection ended; reconnect normally. */
    CLOSED("closed"),
    /** Edge refused the VM bearer; re-fetch VMs. */
    AUTH_REJECTED("auth_rejected"),
    /** Authenticated but not allowed right now. */
    FORBIDDEN("forbidden"),
    /** The Muse removed this device. */
    UNPAIRED("unpaired"),
    STOPPED("stopped");

    public final String value;

    Outcome(String value) {
        this.value = value;
    }

    @Override
    public String toString() {
        return value;
    }
}
