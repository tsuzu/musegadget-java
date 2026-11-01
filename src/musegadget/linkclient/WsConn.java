package musegadget.linkclient;

/**
 * One WebSocket connection carrying binary Noise messages, separated
 * behind an interface so tests can substitute an in-memory connection.
 * {@link #receive()} blocks until a message arrives and throws a
 * MuseGadgetException when the connection is closed or broken.
 */
public interface WsConn {
    /** Sends one binary message. */
    void send(byte[] data);

    /** Receives the next binary message, blocking until one arrives. */
    byte[] receive();

    /** Closes the connection; a blocked {@link #receive()} fails. */
    void close();
}
