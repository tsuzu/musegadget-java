package musegadget.streaming;

import java.util.List;
import java.util.concurrent.Callable;

import musegadget.noise.Transport;

/**
 * What a {@link StreamingRequest} needs from its link session: the send
 * lock ceremony (check runs under the lock, before encryption, so a
 * stale stream consumes no nonce) and the transport itself. Mirrors the
 * streaming.Session interface in the Go port; implemented by
 * musegadget.linkclient.Session.
 */
public interface StreamingSession {

    /**
     * A check run under the session's send lock, before encryption.
     * Throwing (a MuseGadgetException) aborts the send before any nonce
     * is consumed.
     */
    @FunctionalInterface
    interface Check {
        void run();
    }

    /** The session's Noise transport (null before the handshake). */
    Transport transport();

    /**
     * Runs encrypt under the session's send lock and writes the frames
     * it returns. A failed send fails the whole session.
     */
    void sendEncrypted(Callable<List<byte[]>> encrypt, Check check);

    /** Removes the request handler registered for streamId. */
    void unregisterRequest(long streamId);
}
