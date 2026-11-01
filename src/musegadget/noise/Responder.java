package musegadget.noise;

import java.util.Arrays;

/**
 * The peer side of a Noise XX handshake, for protocol verification (tests,
 * fake VMs) (Go: Responder).
 */
public final class Responder {
    private final Xx.SymmetricState ss = new Xx.SymmetricState();
    private final byte[] payload;
    private Xx.X25519KeyPair e;
    private Xx.X25519KeyPair s;
    private byte[] re;
    private int phase = Xx.PHASE_CREATED;

    /** Creates a responder that sends payload in message 2. */
    public Responder(byte[] payload) {
        this.payload = payload == null ? new byte[0] : payload.clone();
    }

    /** Initializes the symmetric state. */
    public void initialize() {
        Xx.requirePhase(phase, Xx.PHASE_CREATED, "initialize");
        ss.initialize();
        phase = Xx.PHASE_INITIALIZED;
    }

    /** Consumes message 1 and returns message 2. */
    public byte[] readMessage1AndWriteMessage2(byte[] msg1) {
        Xx.requirePhase(phase, Xx.PHASE_INITIALIZED, "read_message1_and_write_message2");
        if (msg1.length < Xx.DH_KEY_LEN) {
            phase = Xx.PHASE_DEAD;
            throw new ProtocolError("NoiseXX: message 1 too short ("
                    + msg1.length + " < " + Xx.DH_KEY_LEN + ")");
        }
        try {
            re = Arrays.copyOfRange(msg1, 0, Xx.DH_KEY_LEN);
            ss.mixHash(re);
            ss.decryptAndHash(Arrays.copyOfRange(msg1, Xx.DH_KEY_LEN, msg1.length));

            e = Xx.generateKeyPair();
            ss.mixHash(e.publicBytes());

            byte[] ee = Xx.x25519DH(e.privateKey(), re);
            ss.mixKey(ee);

            s = Xx.generateKeyPair();
            byte[] encS = ss.encryptAndHash(s.publicBytes());

            byte[] es = Xx.x25519DH(s.privateKey(), re);
            ss.mixKey(es);

            byte[] encPayload = ss.encryptAndHash(payload);
            phase = Xx.PHASE_MSG2_READ;
            return Xx.concat(Xx.concat(e.publicBytes(), encS), encPayload);
        } catch (RuntimeException ex) {
            phase = Xx.PHASE_DEAD;
            throw ex;
        }
    }

    /** Consumes message 3. */
    public void readMessage3(byte[] msg3) {
        Xx.requirePhase(phase, Xx.PHASE_MSG2_READ, "read_message3");
        if (msg3.length < Xx.MIN_MSG3_LEN) {
            phase = Xx.PHASE_DEAD;
            throw new ProtocolError("NoiseXX: message 3 too short ("
                    + msg3.length + " < " + Xx.MIN_MSG3_LEN + ")");
        }
        try {
            int offset = 0;
            byte[] rs = ss.decryptAndHash(
                    Arrays.copyOfRange(msg3, offset, offset + Xx.DH_KEY_LEN + Xx.AEAD_TAG_LEN));
            offset += Xx.DH_KEY_LEN + Xx.AEAD_TAG_LEN;

            byte[] se = Xx.x25519DH(e.privateKey(), rs);
            ss.mixKey(se);
            ss.decryptAndHash(Arrays.copyOfRange(msg3, offset, msg3.length));
            phase = Xx.PHASE_MSG3_SENT;
        } catch (RuntimeException ex) {
            phase = Xx.PHASE_DEAD;
            throw ex;
        }
    }

    /**
     * Returns the (send, receive) transport cipher states, in the reference
     * responder's swapped order.
     */
    public CipherState[] split() {
        Xx.requirePhase(phase, Xx.PHASE_MSG3_SENT, "split");
        phase = Xx.PHASE_SPLIT;
        CipherState[] cs = ss.split();
        e = null;
        s = null;
        re = null;
        return new CipherState[]{cs[1], cs[0]};
    }

    /** Returns the current handshake hash. */
    public byte[] handshakeHash() {
        return ss.handshakeHash();
    }
}
