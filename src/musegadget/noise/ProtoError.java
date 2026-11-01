package musegadget.noise;

import musegadget.MuseGadgetException;

/** Raised when a protobuf-style message is malformed (Go: ProtoError). */
public class ProtoError extends MuseGadgetException {
    public ProtoError(String message) {
        super(message);
    }

    public ProtoError(String message, Throwable cause) {
        super(message, cause);
    }
}
