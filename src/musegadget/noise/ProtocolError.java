package musegadget.noise;

import musegadget.MuseGadgetException;

/** Raised when a Noise handshake or transport state machine is violated (Go: ProtocolError). */
public class ProtocolError extends MuseGadgetException {
    public ProtocolError(String message) {
        super(message);
    }

    public ProtocolError(String message, Throwable cause) {
        super(message, cause);
    }
}
