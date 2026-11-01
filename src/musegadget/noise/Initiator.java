package musegadget.noise;

import java.util.Arrays;

/**
 * The device side of a Noise XX handshake (Go: Initiator). Like the
 * reference, it has no persistent static key: a fresh one is generated for
 * message 3, since the VM bearer already authenticated the device at the
 * WebSocket upgrade.
 */
public final class Initiator {
    private final Xx.SymmetricState ss = new Xx.SymmetricState();
    private Xx.X25519KeyPair e;
    private Xx.X25519KeyPair s;
    private byte[] re;
    private byte[] rs;
    private int phase = Xx.PHASE_CREATED;

    /** Creates an initiator in the created phase. */
    public Initiator() {
    }

    /** Initializes the symmetric state. */
    public void initialize() {
        Xx.requirePhase(phase, Xx.PHASE_CREATED, "initialize");
        ss.initialize();
        phase = Xx.PHASE_INITIALIZED;
    }

    /**
     * Generates the ephemeral key and returns message 1 (the 32-byte
     * ephemeral public key).
     */
    public byte[] writeMessage1() {
        Xx.requirePhase(phase, Xx.PHASE_INITIALIZED, "write_message1");
        try {
            e = Xx.generateKeyPair();
            ss.mixHash(e.publicBytes());
            ss.encryptAndHash(new byte[0]);
        } catch (RuntimeException ex) {
            phase = Xx.PHASE_DEAD;
            throw ex;
        }
        phase = Xx.PHASE_MSG1_SENT;
        return e.publicBytes();
    }

    /** Processes message 2 and returns its payload. */
    public byte[] readMessage2(byte[] msg) {
        Xx.requirePhase(phase, Xx.PHASE_MSG1_SENT, "read_message2");
        if (msg.length < Xx.MIN_MSG2_LEN) {
            phase = Xx.PHASE_DEAD;
            throw new ProtocolError("NoiseXX: message 2 too short ("
                    + msg.length + " < " + Xx.MIN_MSG2_LEN + ")");
        }
        try {
            int offset = 0;
            re = Arrays.copyOfRange(msg, offset, offset + Xx.DH_KEY_LEN);
            ss.mixHash(re);
            offset += Xx.DH_KEY_LEN;

            byte[] ee = Xx.x25519DH(e.privateKey(), re);
            ss.mixKey(ee);
            rs = ss.decryptAndHash(Arrays.copyOfRange(msg, offset, offset + Xx.DH_KEY_LEN + Xx.AEAD_TAG_LEN));
            offset += Xx.DH_KEY_LEN + Xx.AEAD_TAG_LEN;

            byte[] es = Xx.x25519DH(e.privateKey(), rs);
            ss.mixKey(es);
            byte[] payload = ss.decryptAndHash(Arrays.copyOfRange(msg, offset, msg.length));
            phase = Xx.PHASE_MSG2_READ;
            return payload;
        } catch (RuntimeException ex) {
            phase = Xx.PHASE_DEAD;
            throw ex;
        }
    }

    /** Generates a fresh static key and returns message 3. */
    public byte[] writeMessage3() {
        Xx.requirePhase(phase, Xx.PHASE_MSG2_READ, "write_message3");
        try {
            s = Xx.generateKeyPair();
            byte[] encS = ss.encryptAndHash(s.publicBytes());
            byte[] se = Xx.x25519DH(s.privateKey(), re);
            ss.mixKey(se);
            byte[] encPayload = ss.encryptAndHash(new byte[0]);
            phase = Xx.PHASE_MSG3_SENT;
            return Xx.concat(encS, encPayload);
        } catch (RuntimeException ex) {
            phase = Xx.PHASE_DEAD;
            throw ex;
        }
    }

    /** Returns the (send, receive) transport cipher states. */
    public CipherState[] split() {
        Xx.requirePhase(phase, Xx.PHASE_MSG3_SENT, "split");
        phase = Xx.PHASE_SPLIT;
        try {
            return ss.split();
        } finally {
            e = null;
            s = null;
            re = null;
            rs = null;
        }
    }

    /** Kills the handshake and drops key material. */
    public void destroy() {
        e = null;
        s = null;
        re = null;
        rs = null;
        phase = Xx.PHASE_DEAD;
    }

    /** Returns the responder's static key, once known (null before message 2). */
    public byte[] remoteStaticPublicKey() {
        return rs == null ? null : rs.clone();
    }

    /** Returns the current handshake hash. */
    public byte[] handshakeHash() {
        return ss.handshakeHash();
    }
}
