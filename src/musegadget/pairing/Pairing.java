package musegadget.pairing;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.AlgorithmParameters;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECFieldFp;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPrivateKeySpec;
import java.security.spec.ECPublicKeySpec;
import java.util.Arrays;

import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import musegadget.MuseGadgetException;
import musegadget.util.Codec;

/**
 * Constants and static helpers of Muse Gadget BLE pairing, protocol
 * version 5, mirroring the Go pairing package (and the reference Python
 * musegadget.pairing). Community mode only: pairing_auth is "none" and the
 * policy is confirm_app. The transcript, key schedule and record encryption
 * match the reference exactly and are verified against
 * tests/vectors/link_pairing_v5.json.
 */
public final class Pairing {
    private Pairing() {
    }

    public static final int VERSION = 5;
    public static final String MODEL = "hatch_link";
    public static final String SUITE = "p256-hkdf-sha256-aes-gcm-v1";

    public static final String POLICY_BUTTON = "confirm_press";
    public static final String POLICY_APP = "confirm_app";

    public static final String AUTH_OFFICIAL = "fleet_ecdsa_p256_v1";
    public static final String AUTH_COMMUNITY = "none";

    public static final int BUTTON_CONFIRM_TIMEOUT_S = 60;

    public static final String RECORD_LABEL = "hatch-link ble setup v1";
    static final String SESSION_ID_LABEL = "hatch-link session id v1";

    public static final int CLIENT_FINISHED_TIMEOUT_S = 60;
    public static final int CONFIRMED_TIMEOUT_S = 120;
    public static final int PROVISIONING_TIMEOUT_S = 120;

    public static final String STATUS_INVALID_HELLO = "error_pairing_invalid_hello";
    public static final String STATUS_DECRYPT = "error_pairing_decrypt";

    public static final int P256_POINT_BYTES = 65;
    public static final int NONCE_BYTES = 16;
    public static final int SESSION_ID_BYTES = 16;
    public static final int TAG_BYTES = 16;
    public static final int MAX_B64_CHARS = 4096;
    public static final int MAX_CIPHERTEXT_B64 = 16384;
    public static final int DIRECTION_TO_DEVICE = 0;
    public static final int DIRECTION_FROM_DEVICE = 1;

    // ------------------------------------------------------------ base64url

    /** Encodes unpadded base64url. */
    public static String b64urlEncode(byte[] data) {
        return Codec.b64urlEncode(data);
    }

    /**
     * Decodes unpadded base64url, rejecting anything the firmware rejects:
     * empty or over-long input, length % 4 == 1, and characters outside the
     * URL-safe alphabet.
     *
     * @throws MuseGadgetException on invalid input (Go: error return)
     */
    public static byte[] b64urlDecode(String text, int maxChars) {
        if (text == null || text.isEmpty() || text.length() > maxChars) {
            throw new MuseGadgetException("invalid base64url length");
        }
        if (text.length() % 4 == 1) {
            throw new MuseGadgetException("invalid base64url");
        }
        for (int i = 0; i < text.length(); i++) {
            if (!isB64urlChar(text.charAt(i))) {
                throw new MuseGadgetException("invalid base64url");
            }
        }
        try {
            return Codec.b64urlDecode(text);
        } catch (IllegalArgumentException e) {
            throw new MuseGadgetException("invalid base64url", e);
        }
    }

    /** Decodes with the default {@link #MAX_B64_CHARS} cap. */
    public static byte[] b64urlDecode(String text) {
        return b64urlDecode(text, MAX_B64_CHARS);
    }

    private static boolean isB64urlChar(char c) {
        return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                || (c >= '0' && c <= '9') || c == '-' || c == '_';
    }

    // ------------------------------------------------------------ counters

    /**
     * Parses a decimal record counter (&lt; 2^64). The value is returned as
     * a long holding the unsigned bit pattern, exactly like Go's uint64.
     *
     * @throws MuseGadgetException on invalid input (Go: error return)
     */
    public static long parseCounter(Object text) {
        if (!(text instanceof String s) || s.isEmpty()) {
            throw new MuseGadgetException("invalid counter");
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') {
                throw new MuseGadgetException("invalid counter");
            }
        }
        try {
            return Long.parseUnsignedLong(s);
        } catch (NumberFormatException e) {
            throw new MuseGadgetException("counter overflow", e);
        }
    }

    // ------------------------------------------------------------ transcript

    /**
     * Builds the canonical v5 transcript; its SHA-256 is the transcript_hash.
     *
     * @throws MuseGadgetException on an unsupported policy, a bad auth
     *         epoch or an empty field (Go: error return)
     */
    public static String buildTranscript(TranscriptParams p) {
        boolean button = POLICY_BUTTON.equals(p.policy);
        if (!button && !(p.community && POLICY_APP.equals(p.policy))) {
            throw new MuseGadgetException("unsupported pairing policy: \"" + p.policy + "\"");
        }
        if (p.community) {
            if (p.authEpoch != 0) {
                throw new MuseGadgetException("invalid auth epoch: " + p.authEpoch);
            }
        } else if (p.authEpoch <= 0) {
            throw new MuseGadgetException("invalid auth epoch: " + p.authEpoch);
        }
        for (String field : new String[]{p.deviceId, p.nodeId, p.mac, p.firmwareVersion,
                p.mobilePub, p.devicePub, p.mobileNonce, p.deviceNonce}) {
            if (field == null || field.isEmpty()) {
                throw new MuseGadgetException("transcript fields must be non-empty");
            }
        }
        String auth = p.community ? AUTH_COMMUNITY : AUTH_OFFICIAL;
        int confirmTimeout = button ? BUTTON_CONFIRM_TIMEOUT_S : 0;
        String[] lines = {
                "hatch-link-pairing-v" + VERSION,
                "version=" + VERSION,
                "initiator_role=mobile",
                "responder_role=link",
                "device_id=" + p.deviceId,
                "node_id=" + p.nodeId,
                "mac=" + p.mac,
                "model=" + MODEL,
                "firmware_version=" + p.firmwareVersion,
                "selected_cipher_suite=" + SUITE,
                "pairing_auth=" + auth,
                "pairing_auth_epoch=" + p.authEpoch,
                "pairing_policy=" + p.policy,
                "confirm_timeout_seconds=" + confirmTimeout,
                "mobile_pub=" + p.mobilePub,
                "device_pub=" + p.devicePub,
                "mobile_nonce=" + p.mobileNonce,
                "device_nonce=" + p.deviceNonce,
        };
        return String.join("\n", lines);
    }

    // ------------------------------------------------------------ HKDF

    private static byte[] hmacSha256(byte[] key, byte[]... parts) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            for (byte[] part : parts) {
                if (part != null) {
                    mac.update(part);
                }
            }
            return mac.doFinal();
        } catch (Exception e) {
            throw new MuseGadgetException("hmac-sha256 failed", e);
        }
    }

    /** HKDF-Expand (RFC 5869) with SHA-256, as in the Go port. */
    static byte[] hkdfExpandSha256(byte[] prk, byte[] info, int length) {
        byte[] out = new byte[length];
        byte[] t = new byte[0];
        int pos = 0;
        for (int counter = 1; pos < length; counter++) {
            t = hmacSha256(prk, t, info, new byte[]{(byte) counter});
            int n = Math.min(t.length, length - pos);
            System.arraycopy(t, 0, out, pos, n);
            pos += n;
        }
        return out;
    }

    /** Full HKDF (RFC 5869) with SHA-256, as in the Go port. */
    static byte[] hkdfSha256(byte[] ikm, byte[] salt, byte[] info, int length) {
        byte[] prk = hmacSha256(salt, ikm);
        return hkdfExpandSha256(prk, info, length);
    }

    public static byte[] sha256(byte[]... parts) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            for (byte[] part : parts) {
                md.update(part);
            }
            return md.digest();
        } catch (Exception e) {
            throw new MuseGadgetException("sha-256 failed", e);
        }
    }

    // ------------------------------------------------------------ key schedule

    /**
     * Returns (mobile_tx_key, mobile_rx_key, session_id) in a
     * {@link SessionKeys}. mobile_tx_key decrypts records the device
     * receives and mobile_rx_key encrypts records it sends.
     */
    public static SessionKeys deriveSessionKeys(byte[] ecdhSecret, byte[] mobileNonce,
                                                byte[] deviceNonce, byte[] transcriptHash) {
        byte[] salt = sha256(mobileNonce, deviceNonce, transcriptHash);
        byte[] sessionSecret = hkdfSha256(ecdhSecret, salt,
                RECORD_LABEL.getBytes(StandardCharsets.UTF_8), 32);
        byte[] tx = hkdfExpandSha256(sessionSecret, "mobile->device".getBytes(StandardCharsets.UTF_8), 32);
        byte[] rx = hkdfExpandSha256(sessionSecret, "device->mobile".getBytes(StandardCharsets.UTF_8), 32);
        byte[] hash = sha256(SESSION_ID_LABEL.getBytes(StandardCharsets.UTF_8), transcriptHash, ecdhSecret);
        byte[] sessionId = Arrays.copyOf(hash, SESSION_ID_BYTES);
        return new SessionKeys(tx, rx, sessionId);
    }

    // ------------------------------------------------------------ records

    /** The 12-byte AES-GCM nonce for a record. */
    public static byte[] recordNonce(int direction, long counter) {
        byte[] nonce = new byte[12];
        nonce[0] = (byte) direction;
        for (int i = 0; i < 8; i++) {
            nonce[4 + i] = (byte) (counter >>> (56 - 8 * i));
        }
        return nonce;
    }

    /** The additional authenticated data for a record. */
    public static byte[] recordAAD(String sessionIdB64, int direction, long counter) {
        String arrow = direction == DIRECTION_TO_DEVICE ? "m2d" : "d2m";
        return (RECORD_LABEL + "|" + sessionIdB64 + "|" + arrow + "|" + Long.toUnsignedString(counter))
                .getBytes(StandardCharsets.UTF_8);
    }

    // ------------------------------------------------------------ P-256 / JCE

    /** EC parameters for secp256r1 (NIST P-256). */
    public static ECParameterSpec secp256r1Params() {
        try {
            AlgorithmParameters ap = AlgorithmParameters.getInstance("EC");
            ap.init(new ECGenParameterSpec("secp256r1"));
            return ap.getParameterSpec(ECParameterSpec.class);
        } catch (Exception e) {
            throw new MuseGadgetException("secp256r1 unavailable", e);
        }
    }

    /** Generates a fresh secp256r1 key pair. */
    public static KeyPair generateP256KeyPair() {
        try {
            KeyPairGenerator gen = KeyPairGenerator.getInstance("EC");
            gen.initialize(new ECGenParameterSpec("secp256r1"));
            return gen.generateKeyPair();
        } catch (Exception e) {
            throw new MuseGadgetException("EC key generation failed", e);
        }
    }

    /** Encodes a public key as the 65-byte uncompressed point (0x04|X|Y). */
    public static byte[] encodePublicPoint(ECPublicKey key) {
        byte[] out = new byte[P256_POINT_BYTES];
        out[0] = 0x04;
        writeFixed32(out, 1, key.getW().getAffineX());
        writeFixed32(out, 33, key.getW().getAffineY());
        return out;
    }

    private static void writeFixed32(byte[] out, int offset, BigInteger value) {
        byte[] raw = value.toByteArray();
        int src = 0;
        if (raw.length == 33 && raw[0] == 0) {
            src = 1;
        }
        int len = raw.length - src;
        if (len > 32) {
            throw new MuseGadgetException("EC coordinate too large");
        }
        System.arraycopy(raw, src, out, offset + (32 - len), len);
    }

    /**
     * Rebuilds a public key from a 65-byte uncompressed point, rejecting
     * points that are not on secp256r1 (Go: ecdh P256().NewPublicKey).
     */
    public static ECPublicKey publicKeyFromPoint(byte[] point) {
        if (point == null || point.length != P256_POINT_BYTES || point[0] != 0x04) {
            throw new MuseGadgetException("invalid P-256 point encoding");
        }
        BigInteger x = new BigInteger(1, Arrays.copyOfRange(point, 1, 33));
        BigInteger y = new BigInteger(1, Arrays.copyOfRange(point, 33, 65));
        ECParameterSpec params = secp256r1Params();
        if (!isOnCurve(params, x, y)) {
            throw new MuseGadgetException("P-256 point is not on the curve");
        }
        try {
            KeyFactory kf = KeyFactory.getInstance("EC");
            return (ECPublicKey) kf.generatePublic(new ECPublicKeySpec(new ECPoint(x, y), params));
        } catch (Exception e) {
            throw new MuseGadgetException("invalid P-256 public key", e);
        }
    }

    private static boolean isOnCurve(ECParameterSpec params, BigInteger x, BigInteger y) {
        BigInteger p = ((ECFieldFp) params.getCurve().getField()).getP();
        if (x.signum() < 0 || y.signum() < 0 || x.compareTo(p) >= 0 || y.compareTo(p) >= 0) {
            return false;
        }
        // y^2 == x^3 + a*x + b (mod p)
        BigInteger lhs = y.multiply(y).mod(p);
        BigInteger rhs = x.multiply(x).mod(p).multiply(x)
                .add(params.getCurve().getA().multiply(x))
                .add(params.getCurve().getB()).mod(p);
        return lhs.equals(rhs);
    }

    /**
     * Rebuilds a key pair from a private scalar, the way the Go tests do
     * with ecdh.P256().NewPrivateKey(scalar): the private key is an
     * ECPrivateKeySpec over the scalar and the public point is scalar * G
     * (computed here with plain BigInteger EC arithmetic, as the JDK exposes
     * no scalar multiplication).
     */
    public static KeyPair keyPairFromScalar(byte[] scalar) {
        ECParameterSpec params = secp256r1Params();
        BigInteger s = new BigInteger(1, scalar);
        if (s.signum() <= 0 || s.compareTo(params.getOrder()) >= 0) {
            throw new MuseGadgetException("invalid P-256 private scalar");
        }
        ECPoint pub = scalarMultiply(params, params.getGenerator(), s);
        try {
            KeyFactory kf = KeyFactory.getInstance("EC");
            ECPrivateKey priv = (ECPrivateKey) kf.generatePrivate(new ECPrivateKeySpec(s, params));
            ECPublicKey pubKey = (ECPublicKey) kf.generatePublic(new ECPublicKeySpec(pub, params));
            return new KeyPair(pubKey, priv);
        } catch (Exception e) {
            throw new MuseGadgetException("invalid P-256 private scalar", e);
        }
    }

    private static ECPoint scalarMultiply(ECParameterSpec params, ECPoint point, BigInteger k) {
        BigInteger p = ((ECFieldFp) params.getCurve().getField()).getP();
        BigInteger a = params.getCurve().getA();
        BigInteger[] result = null; // null = point at infinity
        BigInteger[] addend = {point.getAffineX(), point.getAffineY()};
        for (int i = 0; i < k.bitLength(); i++) {
            if (k.testBit(i)) {
                result = pointAdd(result, addend, p, a);
            }
            addend = pointAdd(addend, addend, p, a);
        }
        if (result == null) {
            throw new MuseGadgetException("scalar multiplication gave the point at infinity");
        }
        return new ECPoint(result[0], result[1]);
    }

    private static BigInteger[] pointAdd(BigInteger[] p1, BigInteger[] p2, BigInteger p, BigInteger a) {
        if (p1 == null) {
            return p2;
        }
        if (p2 == null) {
            return p1;
        }
        BigInteger x1 = p1[0], y1 = p1[1], x2 = p2[0], y2 = p2[1];
        BigInteger slope;
        if (x1.equals(x2)) {
            if (!y1.equals(y2) || y1.signum() == 0) {
                return null; // P + (-P), or doubling a point with y == 0
            }
            // doubling: slope = (3*x1^2 + a) / (2*y1)
            BigInteger num = x1.multiply(x1).mod(p).multiply(BigInteger.valueOf(3)).add(a).mod(p);
            BigInteger den = y1.multiply(BigInteger.TWO).mod(p);
            slope = num.multiply(den.modInverse(p)).mod(p);
        } else {
            BigInteger num = y2.subtract(y1).mod(p);
            BigInteger den = x2.subtract(x1).mod(p);
            slope = num.multiply(den.modInverse(p)).mod(p);
        }
        BigInteger x3 = slope.multiply(slope).subtract(x1).subtract(x2).mod(p);
        BigInteger y3 = slope.multiply(x1.subtract(x3)).subtract(y1).mod(p);
        return new BigInteger[]{x3, y3};
    }

    /**
     * Raw ECDH on secp256r1; the shared secret is normalized to the 32-byte
     * X coordinate, as Go's ecdh ECDH() returns it.
     */
    public static byte[] ecdh(ECPrivateKey priv, ECPublicKey pub) {
        try {
            KeyAgreement ka = KeyAgreement.getInstance("ECDH");
            ka.init(priv);
            ka.doPhase(pub, true);
            byte[] secret = ka.generateSecret();
            if (secret.length == 32) {
                return secret;
            }
            if (secret.length < 32) {
                byte[] out = new byte[32];
                System.arraycopy(secret, 0, out, 32 - secret.length, secret.length);
                return out;
            }
            // Longer than the field size: only acceptable as leading zeros.
            int extra = secret.length - 32;
            for (int i = 0; i < extra; i++) {
                if (secret[i] != 0) {
                    throw new MuseGadgetException("ECDH secret too large");
                }
            }
            return Arrays.copyOfRange(secret, extra, secret.length);
        } catch (MuseGadgetException e) {
            throw e;
        } catch (Exception e) {
            throw new MuseGadgetException("ECDH failed", e);
        }
    }
}
