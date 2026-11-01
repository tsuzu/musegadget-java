package musegadget.pairing;

/**
 * Result of {@link Pairing#deriveSessionKeys}: (mobile_tx_key, mobile_rx_key,
 * session_id). {@code tx} decrypts records the device receives and
 * {@code rx} encrypts records it sends.
 */
public final class SessionKeys {
    public final byte[] tx;
    public final byte[] rx;
    public final byte[] sessionId;

    public SessionKeys(byte[] tx, byte[] rx, byte[] sessionId) {
        this.tx = tx;
        this.rx = rx;
        this.sessionId = sessionId;
    }
}
