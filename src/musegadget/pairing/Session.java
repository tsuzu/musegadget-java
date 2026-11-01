package musegadget.pairing;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.SecureRandom;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.DoubleSupplier;
import java.util.function.IntFunction;
import java.util.function.Supplier;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import musegadget.MuseGadgetException;
import musegadget.wirejson.JNum;
import musegadget.wirejson.Obj;
import musegadget.wirejson.WireJson;

/**
 * One device's pairing state; safe for concurrent use, mirroring Go's
 * pairing.Session. Methods that advance the handshake return a nonzero
 * generation token; deferred work should hold on to it and check
 * {@link #isCurrent(long)} before acting.
 */
public final class Session {
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private final String nodeId;
    private final String deviceId;
    private final String mac;
    private final String firmware;
    private final String sdkToken;
    private final DoubleSupplier clock;
    private final Supplier<KeyPair> generateKey;
    private final IntFunction<byte[]> randomBytes;

    private long generation;
    private State state;
    private double deadline;
    private byte[] rxKey; // mobile_tx key: opens records the device receives
    private byte[] txKey; // mobile_rx key: seals records the device sends
    private String sessionIdB64 = "";
    private long rxCounter;
    private long txCounter;

    /** Creates a session in the idle state. */
    public Session(Options opts) {
        if (opts == null) {
            opts = new Options();
        }
        this.nodeId = opts.nodeId;
        this.deviceId = opts.deviceId;
        this.mac = opts.mac;
        this.firmware = (opts.firmwareVersion == null || opts.firmwareVersion.isEmpty())
                ? "unknown" : opts.firmwareVersion;
        this.sdkToken = opts.sdkToken;
        if (opts.clock != null) {
            this.clock = opts.clock;
        } else {
            long start = System.nanoTime();
            this.clock = () -> (System.nanoTime() - start) / 1e9;
        }
        this.generateKey = opts.generateKey != null ? opts.generateKey : Pairing::generateP256KeyPair;
        if (opts.randomBytes != null) {
            this.randomBytes = opts.randomBytes;
        } else {
            this.randomBytes = n -> {
                byte[] b = new byte[n];
                SECURE_RANDOM.nextBytes(b);
                return b;
            };
        }
        resetLocked();
    }

    /** Returns the pairing fields for the get_device_info response. */
    public Obj deviceInfo() {
        return new Obj()
                .set("device_id", deviceId)
                .set("mac", mac)
                .set("model", Pairing.MODEL)
                .set("pairing_protocol", (long) Pairing.VERSION)
                .set("pairing_auth", Pairing.AUTH_COMMUNITY)
                .set("pairing_auth_epoch", 0L)
                .set("pairing_policy", Pairing.POLICY_APP);
    }

    /** Returns the current state, applying expiry. */
    public synchronized State state() {
        expireLocked();
        return state;
    }

    /** Reports whether the session is confirmed (ready/provisioning). */
    public boolean confirmed() {
        State s = state();
        return s == State.READY || s == State.PROVISIONING;
    }

    /** Returns the current generation token. */
    public synchronized long generation() {
        return generation;
    }

    /** Reports whether generation is the live one. */
    public synchronized boolean isCurrent(long gen) {
        return gen != 0 && gen == generation;
    }

    /** Clears the session and advances the generation. */
    public synchronized void reset() {
        resetLocked();
    }

    /**
     * Starts a session from a pairing_client_hello message and returns the
     * pairing_ready reply.
     *
     * @throws PairingError with {@link Pairing#STATUS_INVALID_HELLO} on any
     *         validation failure
     */
    public Obj handleHello(Map<String, Object> message) {
        if (message == null
                || !isVersion5(message.get("version"))
                || !Pairing.AUTH_COMMUNITY.equals(message.get("pairing_auth"))
                || !Pairing.POLICY_APP.equals(message.get("pairing_policy"))) {
            throw new PairingError(Pairing.STATUS_INVALID_HELLO);
        }
        synchronized (this) {
            resetLocked();

            byte[] mobilePub;
            byte[] mobileNonce;
            ECPublicKey peer;
            try {
                Object pubObj = message.get("mobile_pub");
                Object nonceObj = message.get("mobile_nonce");
                if (!(pubObj instanceof String) || !(nonceObj instanceof String)) {
                    throw new MuseGadgetException("invalid hello key material");
                }
                mobilePub = Pairing.b64urlDecode((String) pubObj, Pairing.MAX_B64_CHARS);
                mobileNonce = Pairing.b64urlDecode((String) nonceObj, Pairing.MAX_B64_CHARS);
                if (mobilePub.length != Pairing.P256_POINT_BYTES || mobilePub[0] != 0x04
                        || mobileNonce.length != Pairing.NONCE_BYTES) {
                    throw new MuseGadgetException("invalid hello key material");
                }
                peer = Pairing.publicKeyFromPoint(mobilePub);
            } catch (RuntimeException e) {
                resetLocked();
                throw new PairingError(Pairing.STATUS_INVALID_HELLO);
            }

            KeyPair deviceKey;
            byte[] devicePub;
            byte[] deviceNonce;
            byte[] transcriptHash;
            SessionKeys keys;
            try {
                deviceKey = generateKey.get();
                if (deviceKey == null || !(deviceKey.getPublic() instanceof ECPublicKey)
                        || !(deviceKey.getPrivate() instanceof ECPrivateKey)) {
                    throw new MuseGadgetException("invalid device key");
                }
                devicePub = Pairing.encodePublicPoint((ECPublicKey) deviceKey.getPublic());
                deviceNonce = randomBytes.apply(Pairing.NONCE_BYTES);
                if (deviceNonce == null || deviceNonce.length != Pairing.NONCE_BYTES) {
                    throw new MuseGadgetException("invalid device nonce");
                }
                String transcript = Pairing.buildTranscript(new TranscriptParams(
                        true, 0, Pairing.POLICY_APP,
                        deviceId, nodeId, mac, firmware,
                        Pairing.b64urlEncode(mobilePub),
                        Pairing.b64urlEncode(devicePub),
                        Pairing.b64urlEncode(mobileNonce),
                        Pairing.b64urlEncode(deviceNonce)));
                transcriptHash = Pairing.sha256(transcript.getBytes(StandardCharsets.UTF_8));
                byte[] secret = Pairing.ecdh((ECPrivateKey) deviceKey.getPrivate(), peer);
                keys = Pairing.deriveSessionKeys(secret, mobileNonce, deviceNonce, transcriptHash);
            } catch (RuntimeException e) {
                resetLocked();
                throw new PairingError(Pairing.STATUS_INVALID_HELLO);
            }

            this.rxKey = keys.tx;
            this.txKey = keys.rx;
            this.sessionIdB64 = Pairing.b64urlEncode(keys.sessionId);
            this.rxCounter = 0;
            this.txCounter = 0;
            this.state = State.WAIT_CLIENT_FINISHED;
            this.deadline = clock.getAsDouble() + Pairing.CLIENT_FINISHED_TIMEOUT_S;
            return new Obj()
                    .set("type", "pairing_ready")
                    .set("version", (long) Pairing.VERSION)
                    .set("device_id", deviceId)
                    .set("node_id", nodeId)
                    .set("mac", mac)
                    .set("model", Pairing.MODEL)
                    .set("firmware_version", firmware)
                    .set("pairing_auth", Pairing.AUTH_COMMUNITY)
                    .set("pairing_auth_epoch", 0L)
                    .set("pairing_policy", Pairing.POLICY_APP)
                    .set("device_pub", Pairing.b64urlEncode(devicePub))
                    .set("device_nonce", Pairing.b64urlEncode(deviceNonce))
                    .set("transcript_hash", Pairing.b64urlEncode(transcriptHash))
                    .set("session_id", sessionIdB64);
        }
    }

    private static boolean isVersion5(Object v) {
        // Mirrors Go's helloVersion plus Python's bool rejection: a JSON
        // number (JNum), or any Java Number, equal to 5; booleans never.
        if (v instanceof Boolean) {
            return false;
        }
        if (v instanceof JNum n) {
            try {
                return n.doubleValue() == Pairing.VERSION;
            } catch (RuntimeException e) {
                return false;
            }
        }
        if (v instanceof Number num) {
            return num.doubleValue() == Pairing.VERSION;
        }
        return false;
    }

    /**
     * Opens one mobile-to-device pairing_encrypted record and returns its
     * plaintext. Any failure (wrong session, skipped or replayed counter,
     * bad tag, expiry) clears the session, as the firmware does.
     *
     * @throws PairingError with {@link Pairing#STATUS_DECRYPT} on any failure
     */
    public synchronized String decrypt(Map<String, Object> envelope) {
        if (expireLocked() || state == State.IDLE) {
            resetLocked();
            throw new PairingError(Pairing.STATUS_DECRYPT);
        }
        String plaintext;
        try {
            Object sid = envelope == null ? null : envelope.get("session_id");
            if (!(sid instanceof String) || !sid.equals(sessionIdB64)) {
                throw new MuseGadgetException("wrong session");
            }
            long counter = Pairing.parseCounter(envelope.get("counter"));
            if (counter != rxCounter) {
                throw new MuseGadgetException("unexpected counter");
            }
            Object ctObj = envelope.get("ciphertext");
            Object tagObj = envelope.get("tag");
            if (!(ctObj instanceof String) || !(tagObj instanceof String)) {
                throw new MuseGadgetException("invalid record encoding");
            }
            byte[] ciphertext = Pairing.b64urlDecode((String) ctObj, Pairing.MAX_CIPHERTEXT_B64);
            byte[] tag = Pairing.b64urlDecode((String) tagObj, Pairing.MAX_B64_CHARS);
            if (tag.length != Pairing.TAG_BYTES) {
                throw new MuseGadgetException("invalid tag length");
            }
            byte[] sealed = new byte[ciphertext.length + tag.length];
            System.arraycopy(ciphertext, 0, sealed, 0, ciphertext.length);
            System.arraycopy(tag, 0, sealed, ciphertext.length, tag.length);
            byte[] plain = gcmOpen(rxKey,
                    Pairing.recordNonce(Pairing.DIRECTION_TO_DEVICE, counter),
                    Pairing.recordAAD(sessionIdB64, Pairing.DIRECTION_TO_DEVICE, counter),
                    sealed);
            plaintext = decodeUtf8Strict(plain);
        } catch (PairingError e) {
            throw e;
        } catch (RuntimeException e) {
            resetLocked();
            throw new PairingError(Pairing.STATUS_DECRYPT);
        }
        rxCounter++;
        return plaintext;
    }

    /**
     * Confirms the session after the first decrypted record. The command
     * must be exactly {"action": "pairing_client_finished"} and must have
     * been the first record. Returns the new generation, or 0 (after
     * clearing the session) if the record is invalid.
     */
    public synchronized long handleClientFinished(Map<String, Object> command) {
        boolean ok = command != null
                && command.size() == 1
                && "pairing_client_finished".equals(command.get("action"))
                && !expireLocked()
                && state == State.WAIT_CLIENT_FINISHED
                && rxCounter == 1;
        if (!ok) {
            resetLocked();
            return 0;
        }
        advanceGenerationLocked();
        state = State.READY;
        deadline = clock.getAsDouble() + Pairing.CONFIRMED_TIMEOUT_S;
        return generation;
    }

    /**
     * Enters provisioning from a confirmed session and returns its
     * generation (0 when the session is not confirmed).
     */
    public synchronized long markProvisioning() {
        if (!expireLocked() && state == State.READY) {
            advanceGenerationLocked();
            state = State.PROVISIONING;
            deadline = clock.getAsDouble() + Pairing.PROVISIONING_TIMEOUT_S;
        }
        if (state == State.PROVISIONING) {
            return generation;
        }
        return 0;
    }

    /** Extends the provisioning window for a live generation. */
    public synchronized boolean extendProvisioning(long gen) {
        if (provisioningLocked(gen)) {
            deadline = clock.getAsDouble() + Pairing.PROVISIONING_TIMEOUT_S;
            return true;
        }
        return false;
    }

    /**
     * Runs commit under the pairing lock if the session is still valid.
     * commit must only persist local state; no network or BLE calls.
     */
    public synchronized boolean commitProvisioning(long gen, BooleanSupplier commit) {
        return provisioningLocked(gen) && commit.getAsBoolean();
    }

    /**
     * Seals a device-to-mobile record. The result has ok=false when there
     * is no active session, or when a nonzero generation no longer matches
     * (the work it belongs to is stale).
     */
    public synchronized EncryptResult encryptJSON(String plaintext, long gen) {
        if ((gen != 0 && gen != generation) || expireLocked() || state == State.IDLE) {
            return new EncryptResult(null, false);
        }
        long counter = txCounter;
        byte[] sealed = gcmSeal(txKey,
                Pairing.recordNonce(Pairing.DIRECTION_FROM_DEVICE, counter),
                Pairing.recordAAD(sessionIdB64, Pairing.DIRECTION_FROM_DEVICE, counter),
                plaintext.getBytes(StandardCharsets.UTF_8));
        txCounter++;
        int ctLen = sealed.length - Pairing.TAG_BYTES;
        byte[] ct = new byte[ctLen];
        byte[] tag = new byte[Pairing.TAG_BYTES];
        System.arraycopy(sealed, 0, ct, 0, ctLen);
        System.arraycopy(sealed, ctLen, tag, 0, Pairing.TAG_BYTES);
        Obj envelope = new Obj()
                .set("type", "pairing_encrypted")
                .set("session_id", sessionIdB64)
                .set("counter", Long.toUnsignedString(counter))
                .set("ciphertext", Pairing.b64urlEncode(ct))
                .set("tag", Pairing.b64urlEncode(tag));
        return new EncryptResult(envelope, true);
    }

    /**
     * Seals a {"type":"status",...} record, adding the SDK token only for
     * the pairing_confirmed status, as the reference does.
     */
    public EncryptResult encryptStatus(String status, long gen) {
        Obj message = new Obj()
                .set("type", "status")
                .set("status", status);
        if (sdkToken != null && !sdkToken.isEmpty() && "pairing_confirmed".equals(status)) {
            message.set("sdk_token", sdkToken);
        }
        String plaintext = new String(WireJson.marshal(message), StandardCharsets.UTF_8);
        return encryptJSON(plaintext, gen);
    }

    // ------------------------------------------------------------ internals

    private boolean provisioningLocked(long gen) {
        return gen != 0 && gen == generation
                && !expireLocked() && state == State.PROVISIONING;
    }

    private void advanceGenerationLocked() {
        generation++;
    }

    private void resetLocked() {
        advanceGenerationLocked();
        clearLocked();
    }

    private void clearLocked() {
        state = State.IDLE;
        deadline = 0;
        rxKey = null;
        txKey = null;
        sessionIdB64 = "";
        rxCounter = 0;
        txCounter = 0;
    }

    private boolean expireLocked() {
        if (state == State.IDLE || clock.getAsDouble() <= deadline) {
            return false;
        }
        // Drop the keys but keep the generation, so the owner of the expired
        // session can still recognise it and close the connection.
        clearLocked();
        return true;
    }

    private static byte[] gcmSeal(byte[] key, byte[] nonce, byte[] aad, byte[] plaintext) {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"),
                    new GCMParameterSpec(Pairing.TAG_BYTES * 8, nonce));
            cipher.updateAAD(aad);
            return cipher.doFinal(plaintext);
        } catch (Exception e) {
            throw new MuseGadgetException("AES-GCM seal failed", e);
        }
    }

    private static byte[] gcmOpen(byte[] key, byte[] nonce, byte[] aad, byte[] sealed) {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"),
                    new GCMParameterSpec(Pairing.TAG_BYTES * 8, nonce));
            cipher.updateAAD(aad);
            return cipher.doFinal(sealed);
        } catch (Exception e) {
            throw new MuseGadgetException("AES-GCM open failed", e);
        }
    }

    private static String decodeUtf8Strict(byte[] bytes) {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            throw new MuseGadgetException("record plaintext is not valid UTF-8", e);
        }
    }
}
