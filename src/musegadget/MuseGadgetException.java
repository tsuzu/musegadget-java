package musegadget;

/** Unchecked exception used across the musegadget packages, mirroring Go error returns. */
public class MuseGadgetException extends RuntimeException {
    public MuseGadgetException(String message) {
        super(message);
    }

    public MuseGadgetException(String message, Throwable cause) {
        super(message, cause);
    }
}
