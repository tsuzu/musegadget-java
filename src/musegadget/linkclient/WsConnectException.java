package musegadget.linkclient;

import musegadget.MuseGadgetException;

/**
 * A WebSocket connect failure. {@code statusCode} is the HTTP status of
 * a refused upgrade (401/403 from the edge), or null when the connection
 * failed before any HTTP response.
 */
public class WsConnectException extends MuseGadgetException {
    public final Integer statusCode;

    public WsConnectException(Integer statusCode, String message) {
        super(message);
        this.statusCode = statusCode;
    }

    public WsConnectException(Integer statusCode, String message, Throwable cause) {
        super(message, cause);
        this.statusCode = statusCode;
    }
}
