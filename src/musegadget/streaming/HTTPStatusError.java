package musegadget.streaming;

import musegadget.MuseGadgetException;

/**
 * A non-2xx response head; {@code body} holds up to 64 KiB of the drained
 * response body. Mirrors streaming.HTTPStatusError in the Go port.
 */
public class HTTPStatusError extends MuseGadgetException {
    public final int status;
    public final byte[] body;

    public HTTPStatusError(int status, byte[] body) {
        super("request refused: HTTP " + status);
        this.status = status;
        this.body = body;
    }
}
