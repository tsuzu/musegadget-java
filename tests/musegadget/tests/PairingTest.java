package musegadget.tests;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import musegadget.pairing.EncryptResult;
import musegadget.pairing.Options;
import musegadget.pairing.Pairing;
import musegadget.pairing.PairingError;
import musegadget.pairing.Session;
import musegadget.pairing.SessionKeys;
import musegadget.pairing.State;
import musegadget.pairing.TranscriptParams;
import musegadget.util.Codec;
import musegadget.wirejson.JNum;
import musegadget.wirejson.Obj;
import musegadget.wirejson.WireJson;

/**
 * Port of the Go pairing tests, verified against
 * testdata/link_pairing_v5.json. All three vectors are checked for the
 * transcript, the key schedule (ecdh_secret/session keys/session_id) and
 * the client_finished record decryption; the session-level pairing_ready
 * flow is checked on community_app_v5, the only vector handleHello accepts
 * (Go's HandleHello likewise rejects the confirm_press vectors).
 */
public final class PairingTest {
    private PairingTest() {
    }

    // ------------------------------------------------------------ vectors

    private static final class Vector {
        String name;
        boolean community;
        int pairingAuthEpoch;
        String pairingPolicy;
        String deviceId;
        String nodeId;
        String mac;
        String firmwareVersion;
        String mobilePub;
        String devicePub;
        String mobileNonce;
        String deviceNonce;
        String devicePrivateScalarHex;
        String ecdhSecretHex;
        String transcript;
        String transcriptHash;
        String mobileTxKeyHex;
        String mobileRxKeyHex;
        String sessionId;
        String clientFinishedCiphertext;
        String clientFinishedTag;
        String clientFinishedPlaintext;
        String clientFinishedAad;
    }

    private static String str(Map<String, Object> m, String key) {
        return WireJson.asString(m.get(key));
    }

    private static List<Vector> loadVectors() {
        Path[] candidates = {
                Path.of("testdata/link_pairing_v5.json"),
        };
        byte[] data = null;
        for (Path p : candidates) {
            try {
                if (Files.exists(p)) {
                    data = Files.readAllBytes(p);
                    break;
                }
            } catch (Exception e) {
                throw new AssertionError("reading vectors from " + p + ": " + e);
            }
        }
        if (data == null) {
            throw new AssertionError("link_pairing_v5.json not found in any candidate path");
        }
        Map<String, Object> file = WireJson.asMap(WireJson.decode(data));
        Check.notNull(file, "vector file is an object");
        List<Object> raw = WireJson.asSlice(file.get("vectors"));
        Check.notNull(raw, "vectors array");
        List<Vector> out = new ArrayList<>();
        for (Object o : raw) {
            Map<String, Object> m = WireJson.asMap(o);
            Check.notNull(m, "vector is an object");
            Vector v = new Vector();
            v.name = str(m, "name");
            Boolean community = WireJson.asBool(m.get("community"));
            v.community = community != null && community;
            Long epoch = WireJson.asInt64(m.get("pairing_auth_epoch"));
            v.pairingAuthEpoch = epoch == null ? 0 : epoch.intValue();
            v.pairingPolicy = str(m, "pairing_policy");
            v.deviceId = str(m, "device_id");
            v.nodeId = str(m, "node_id");
            v.mac = str(m, "mac");
            v.firmwareVersion = str(m, "firmware_version");
            v.mobilePub = str(m, "mobile_pub");
            v.devicePub = str(m, "device_pub");
            v.mobileNonce = str(m, "mobile_nonce");
            v.deviceNonce = str(m, "device_nonce");
            v.devicePrivateScalarHex = str(m, "device_private_scalar_hex");
            v.ecdhSecretHex = str(m, "ecdh_secret_hex");
            v.transcript = str(m, "transcript");
            v.transcriptHash = str(m, "transcript_hash");
            v.mobileTxKeyHex = str(m, "mobile_tx_key_hex");
            v.mobileRxKeyHex = str(m, "mobile_rx_key_hex");
            v.sessionId = str(m, "session_id");
            v.clientFinishedCiphertext = str(m, "client_finished_ciphertext");
            v.clientFinishedTag = str(m, "client_finished_tag");
            v.clientFinishedPlaintext = str(m, "client_finished_plaintext");
            v.clientFinishedAad = str(m, "client_finished_aad");
            out.add(v);
        }
        Check.eq(3, out.size(), "vector count");
        return out;
    }

    private static Vector appVector() {
        for (Vector v : loadVectors()) {
            if ("community_app_v5".equals(v.name)) {
                return v;
            }
        }
        throw new AssertionError("community_app_v5 vector missing");
    }

    private static byte[] unb64(String s) {
        return Pairing.b64urlDecode(s, Pairing.MAX_B64_CHARS);
    }

    private static final class FakeClock {
        double now;

        double now() {
            return now;
        }

        void advance(double s) {
            now += s;
        }
    }

    private static Session makeDevice(Vector v, FakeClock clock, String sdkToken) {
        KeyPair key = Pairing.keyPairFromScalar(Codec.hexDecode(v.devicePrivateScalarHex));
        byte[] deviceNonce = unb64(v.deviceNonce);
        Options opts = new Options();
        opts.nodeId = v.nodeId;
        opts.deviceId = v.deviceId;
        opts.mac = v.mac;
        opts.firmwareVersion = v.firmwareVersion;
        opts.sdkToken = sdkToken;
        opts.clock = clock::now;
        opts.generateKey = () -> key;
        opts.randomBytes = n -> {
            if (n != deviceNonce.length) {
                throw new AssertionError("randomBytes(" + n + "), device nonce is "
                        + deviceNonce.length + " bytes");
            }
            return deviceNonce.clone();
        };
        return new Session(opts);
    }

    private static Map<String, Object> helloFor(Vector v) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("action", "pairing_client_hello");
        m.put("version", new JNum("5"));
        m.put("pairing_auth", "none");
        m.put("pairing_policy", "confirm_app");
        m.put("mobile_pub", v.mobilePub);
        m.put("mobile_nonce", v.mobileNonce);
        return m;
    }

    private static Map<String, Object> clientFinishedRecord(Vector v) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("action", "pairing_encrypted");
        m.put("session_id", v.sessionId);
        m.put("counter", "0");
        m.put("ciphertext", v.clientFinishedCiphertext);
        m.put("tag", v.clientFinishedTag);
        return m;
    }

    private static String objStr(Obj o, String key) {
        Object v = o.get(key);
        return v instanceof String s ? s : null;
    }

    private static Long objInt(Obj o, String key) {
        return WireJson.asInt64(o.get(key));
    }

    // ------------------------------------------------------------ mobile side

    /** The phone side of a vector session, for round-trip checks. */
    private static final class Mobile {
        final byte[] txKey;
        final byte[] rxKey;
        final String sessionId;

        Mobile(Vector v) {
            this.txKey = Codec.hexDecode(v.mobileTxKeyHex);
            this.rxKey = Codec.hexDecode(v.mobileRxKeyHex);
            this.sessionId = v.sessionId;
        }

        Map<String, Object> seal(String plaintext, long counter) {
            byte[] sealed = gcm(txKey, Cipher.ENCRYPT_MODE,
                    Pairing.recordNonce(Pairing.DIRECTION_TO_DEVICE, counter),
                    Pairing.recordAAD(sessionId, Pairing.DIRECTION_TO_DEVICE, counter),
                    plaintext.getBytes(StandardCharsets.UTF_8));
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("type", "pairing_encrypted");
            m.put("session_id", sessionId);
            m.put("counter", Long.toUnsignedString(counter));
            m.put("ciphertext", Pairing.b64urlEncode(
                    java.util.Arrays.copyOf(sealed, sealed.length - 16)));
            m.put("tag", Pairing.b64urlEncode(java.util.Arrays.copyOfRange(
                    sealed, sealed.length - 16, sealed.length)));
            return m;
        }

        Map<String, Object> open(Obj envelope) {
            long counter = Pairing.parseCounter(envelope.get("counter"));
            byte[] ct = unb64(objStr(envelope, "ciphertext"));
            byte[] tag = unb64(objStr(envelope, "tag"));
            byte[] sealed = new byte[ct.length + tag.length];
            System.arraycopy(ct, 0, sealed, 0, ct.length);
            System.arraycopy(tag, 0, sealed, ct.length, tag.length);
            byte[] plain = gcm(rxKey, Cipher.DECRYPT_MODE,
                    Pairing.recordNonce(Pairing.DIRECTION_FROM_DEVICE, counter),
                    Pairing.recordAAD(sessionId, Pairing.DIRECTION_FROM_DEVICE, counter),
                    sealed);
            return WireJson.decodeMap(plain);
        }
    }

    private static byte[] gcm(byte[] key, int mode, byte[] nonce, byte[] aad, byte[] input) {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
            cipher.updateAAD(aad);
            return cipher.doFinal(input);
        } catch (Exception e) {
            throw new AssertionError("mobile GCM failed: " + e);
        }
    }

    // ------------------------------------------------------------ tests

    public static void runAll() {
        transcriptMatchesEveryVector();
        ecdhSecretMatchesEveryVector();
        keyScheduleMatchesEveryVector();
        clientFinishedDecryptsForEveryVector();
        transcriptRejectsAppPolicyForOfficialDevices();
        deviceInfoAdvertisesCommunityApp();
        helloProducesVectorPairingReady();
        fullAppConfirmedHandshake();
        pairingConfirmedCarriesSDKToken();
        decryptRejectsReplayAndClearsSession();
        helloRejectsBadVersionAndPolicy();
        sessionExpiryClearsKeys();
    }

    private static void transcriptMatchesEveryVector() {
        for (Vector v : loadVectors()) {
            String transcript = Pairing.buildTranscript(new TranscriptParams(
                    v.community, v.pairingAuthEpoch, v.pairingPolicy,
                    v.deviceId, v.nodeId, v.mac, v.firmwareVersion,
                    v.mobilePub, v.devicePub, v.mobileNonce, v.deviceNonce));
            Check.eq(v.transcript, transcript, v.name + ": transcript");
            byte[] hash = Pairing.sha256(transcript.getBytes(StandardCharsets.UTF_8));
            Check.eq(v.transcriptHash, Pairing.b64urlEncode(hash), v.name + ": transcript_hash");
        }
    }

    private static void ecdhSecretMatchesEveryVector() {
        for (Vector v : loadVectors()) {
            KeyPair device = Pairing.keyPairFromScalar(Codec.hexDecode(v.devicePrivateScalarHex));
            // The rebuilt device key must reproduce the vector device_pub.
            Check.eq(v.devicePub, Pairing.b64urlEncode(Pairing.encodePublicPoint(
                    (java.security.interfaces.ECPublicKey) device.getPublic())),
                    v.name + ": device_pub from scalar");
            byte[] secret = Pairing.ecdh(
                    (java.security.interfaces.ECPrivateKey) device.getPrivate(),
                    Pairing.publicKeyFromPoint(unb64(v.mobilePub)));
            Check.eq(v.ecdhSecretHex, Codec.hexEncode(secret), v.name + ": ecdh_secret");
        }
    }

    private static void keyScheduleMatchesEveryVector() {
        for (Vector v : loadVectors()) {
            SessionKeys keys = Pairing.deriveSessionKeys(
                    Codec.hexDecode(v.ecdhSecretHex),
                    unb64(v.mobileNonce), unb64(v.deviceNonce), unb64(v.transcriptHash));
            Check.eq(v.mobileTxKeyHex, Codec.hexEncode(keys.tx), v.name + ": mobile_tx");
            Check.eq(v.mobileRxKeyHex, Codec.hexEncode(keys.rx), v.name + ": mobile_rx");
            Check.eq(v.sessionId, Pairing.b64urlEncode(keys.sessionId), v.name + ": session_id");
        }
    }

    private static void clientFinishedDecryptsForEveryVector() {
        for (Vector v : loadVectors()) {
            SessionKeys keys = Pairing.deriveSessionKeys(
                    Codec.hexDecode(v.ecdhSecretHex),
                    unb64(v.mobileNonce), unb64(v.deviceNonce), unb64(v.transcriptHash));
            byte[] aad = Pairing.recordAAD(v.sessionId, Pairing.DIRECTION_TO_DEVICE, 0);
            if (v.clientFinishedAad != null) {
                Check.eq(v.clientFinishedAad,
                        new String(aad, StandardCharsets.UTF_8), v.name + ": client_finished_aad");
            }
            byte[] ct = unb64(v.clientFinishedCiphertext);
            byte[] tag = unb64(v.clientFinishedTag);
            byte[] sealed = new byte[ct.length + tag.length];
            System.arraycopy(ct, 0, sealed, 0, ct.length);
            System.arraycopy(tag, 0, sealed, ct.length, tag.length);
            byte[] plain = gcm(keys.tx, Cipher.DECRYPT_MODE,
                    Pairing.recordNonce(Pairing.DIRECTION_TO_DEVICE, 0), aad, sealed);
            Check.eq(v.clientFinishedPlaintext,
                    new String(plain, StandardCharsets.UTF_8),
                    v.name + ": client_finished plaintext");
        }
    }

    private static void transcriptRejectsAppPolicyForOfficialDevices() {
        boolean threw = false;
        try {
            Pairing.buildTranscript(new TranscriptParams(
                    false, 1, "confirm_app", "d", "n", "m", "1", "a", "b", "c", "e"));
        } catch (RuntimeException e) {
            threw = true;
        }
        Check.isTrue(threw, "official + confirm_app must be rejected");
    }

    private static void deviceInfoAdvertisesCommunityApp() {
        Vector v = appVector();
        Session device = makeDevice(v, new FakeClock(), "");
        Obj info = device.deviceInfo();
        Check.eq(7, info.size(), "device_info field count");
        Check.eq(v.deviceId, objStr(info, "device_id"), "device_info device_id");
        Check.eq(v.mac, objStr(info, "mac"), "device_info mac");
        Check.eq("hatch_link", objStr(info, "model"), "device_info model");
        Check.eq(5L, objInt(info, "pairing_protocol"), "device_info pairing_protocol");
        Check.eq("none", objStr(info, "pairing_auth"), "device_info pairing_auth");
        Check.eq(0L, objInt(info, "pairing_auth_epoch"), "device_info pairing_auth_epoch");
        Check.eq("confirm_app", objStr(info, "pairing_policy"), "device_info pairing_policy");
    }

    private static void helloProducesVectorPairingReady() {
        Vector v = appVector();
        Session device = makeDevice(v, new FakeClock(), "");
        Obj ready = device.handleHello(helloFor(v));
        Check.eq(14, ready.size(), "pairing_ready field count");
        Check.eq("pairing_ready", objStr(ready, "type"), "ready type");
        Check.eq(5L, objInt(ready, "version"), "ready version");
        Check.eq(v.deviceId, objStr(ready, "device_id"), "ready device_id");
        Check.eq(v.nodeId, objStr(ready, "node_id"), "ready node_id");
        Check.eq(v.mac, objStr(ready, "mac"), "ready mac");
        Check.eq("hatch_link", objStr(ready, "model"), "ready model");
        Check.eq(v.firmwareVersion, objStr(ready, "firmware_version"), "ready firmware_version");
        Check.eq("none", objStr(ready, "pairing_auth"), "ready pairing_auth");
        Check.eq(0L, objInt(ready, "pairing_auth_epoch"), "ready pairing_auth_epoch");
        Check.eq("confirm_app", objStr(ready, "pairing_policy"), "ready pairing_policy");
        Check.eq(v.devicePub, objStr(ready, "device_pub"), "ready device_pub");
        Check.eq(v.deviceNonce, objStr(ready, "device_nonce"), "ready device_nonce");
        Check.eq(v.transcriptHash, objStr(ready, "transcript_hash"), "ready transcript_hash");
        Check.eq(v.sessionId, objStr(ready, "session_id"), "ready session_id");
        Check.eq(State.WAIT_CLIENT_FINISHED, device.state(), "state after hello");
        Check.eq("wait_client_finished", device.state().toString(), "state string after hello");
    }

    private static void fullAppConfirmedHandshake() {
        Vector v = appVector();
        FakeClock clock = new FakeClock();
        Session device = makeDevice(v, clock, "");
        device.handleHello(helloFor(v));
        String plaintext = device.decrypt(clientFinishedRecord(v));
        Check.eq(v.clientFinishedPlaintext, plaintext, "client_finished plaintext");
        Map<String, Object> command = WireJson.decodeMap(plaintext.getBytes(StandardCharsets.UTF_8));
        long generation = device.handleClientFinished(command);
        Check.isTrue(generation != 0, "handle_client_finished returned 0");
        Check.isTrue(device.confirmed(), "device not confirmed after client_finished");
        Check.isTrue(device.isCurrent(generation), "generation is current");

        Mobile phone = new Mobile(v);
        EncryptResult enc = device.encryptStatus("pairing_confirmed", generation);
        Check.isTrue(enc.ok, "encrypt_status returned not-ok");
        Check.notNull(enc.envelope, "encrypt_status envelope");
        Map<String, Object> confirmed = phone.open(enc.envelope);
        Check.eq("status", WireJson.asString(confirmed.get("type")), "confirmed type");
        Check.eq("pairing_confirmed", WireJson.asString(confirmed.get("status")), "confirmed status");
        Check.isFalse(confirmed.containsKey("sdk_token"),
                "status carried an sdk_token but none was bound");

        String scan = device.decrypt(phone.seal("{\"action\":\"wifi_scan\"}", 1));
        Map<String, Object> decoded = WireJson.decodeMap(scan.getBytes(StandardCharsets.UTF_8));
        Check.eq("wifi_scan", WireJson.asString(decoded.get("action")), "wifi_scan action");
    }

    private static void pairingConfirmedCarriesSDKToken() {
        Vector v = appVector();
        Session device = makeDevice(v, new FakeClock(), "mgst_testtoken");
        device.handleHello(helloFor(v));
        String plaintext = device.decrypt(clientFinishedRecord(v));
        Map<String, Object> command = WireJson.decodeMap(plaintext.getBytes(StandardCharsets.UTF_8));
        long generation = device.handleClientFinished(command);
        EncryptResult enc = device.encryptStatus("pairing_confirmed", generation);
        Check.isTrue(enc.ok, "encrypt_status returned not-ok");
        Map<String, Object> confirmed = new Mobile(v).open(enc.envelope);
        Check.eq("mgst_testtoken", WireJson.asString(confirmed.get("sdk_token")), "sdk_token");
    }

    private static void decryptRejectsReplayAndClearsSession() {
        Vector v = appVector();
        Session device = makeDevice(v, new FakeClock(), "");
        device.handleHello(helloFor(v));
        device.decrypt(clientFinishedRecord(v));
        // Replay of counter 0 must fail and clear the session.
        try {
            device.decrypt(clientFinishedRecord(v));
            throw new AssertionError("replayed record accepted");
        } catch (PairingError e) {
            Check.eq(Pairing.STATUS_DECRYPT, e.status, "replay error status");
        }
        Check.eq(State.IDLE, device.state(), "state after replay");
    }

    private static void helloRejectsBadVersionAndPolicy() {
        Vector v = appVector();
        Session device = makeDevice(v, new FakeClock(), "");
        List<java.util.function.Consumer<Map<String, Object>>> mutations = List.of(
                m -> m.put("version", new JNum("4")),
                m -> m.put("version", Boolean.TRUE),
                m -> m.put("pairing_auth", "fleet_ecdsa_p256_v1"),
                m -> m.put("pairing_policy", "confirm_press"),
                m -> m.put("mobile_pub", "AAAA"));
        for (var mutate : mutations) {
            Map<String, Object> hello = helloFor(v);
            mutate.accept(hello);
            try {
                device.handleHello(hello);
                throw new AssertionError("hello accepted after mutation " + hello);
            } catch (PairingError e) {
                Check.eq(Pairing.STATUS_INVALID_HELLO, e.status, "hello error status");
            }
        }
    }

    private static void sessionExpiryClearsKeys() {
        Vector v = appVector();
        FakeClock clock = new FakeClock();
        Session device = makeDevice(v, clock, "");
        device.handleHello(helloFor(v));
        clock.advance(Pairing.CLIENT_FINISHED_TIMEOUT_S + 1);
        try {
            device.decrypt(clientFinishedRecord(v));
            throw new AssertionError("record accepted after the client-finished window");
        } catch (PairingError e) {
            Check.eq(Pairing.STATUS_DECRYPT, e.status, "expiry error status");
        }
        Check.eq(State.IDLE, device.state(), "state after expiry");
    }
}
