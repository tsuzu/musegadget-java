package musegadget.pairing;

import musegadget.MuseGadgetException;

/**
 * A handshake failure; {@code status} is the wire error to report.
 * Mirrors Go's pairing.Error.
 */
public class PairingError extends MuseGadgetException {
    public final String status;

    public PairingError(String status) {
        super(status);
        this.status = status;
    }

    public String getStatus() {
        return status;
    }
}
