package musegadget.noise;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.MessageDigest;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import musegadget.MuseGadgetException;

/**
 * Noise_XX_25519_AESGCM_SHA256 primitives, mirroring the Go xx.go.
 *
 * <p>This is hand-rolled rather than built on a Noise library because the
 * reference deviates from the Noise spec's AESGCM nonce layout: the IV is
 * four zero bytes followed by the nonce as an 8-byte BIG-endian integer,
 * where the spec (and standard libraries) use little-endian. The deviation
 * is verified byte-for-byte against the Python implementation in tests.
 *
 * <p>X25519 uses the JDK's standard KeyPairGenerator/KeyAgreement ("X25519");
 * raw keys cross the API boundary through their RFC 8410 DER encodings
 * (PKCS#8 for private scalars, SPKI for public keys), whose trailing 32
 * bytes are exactly the RFC 7748 wire bytes.
 */
public final class Xx {
    public static final byte[] PROTOCOL_NAME =
            "Noise_XX_25519_AESGCM_SHA256".getBytes(StandardCharsets.UTF_8);

    public static final int DH_KEY_LEN = 32;
    public static final int AEAD_TAG_LEN = 16;
    public static final int MIN_MSG2_LEN = DH_KEY_LEN + (DH_KEY_LEN + AEAD_TAG_LEN) + AEAD_TAG_LEN;
    public static final int MIN_MSG3_LEN = DH_KEY_LEN + AEAD_TAG_LEN + AEAD_TAG_LEN;
    public static final long MAX_SAFE_NONCE = (1L << 53) - 1;

    // Handshake phases, mirroring the reference's _Phase values.
    static final int PHASE_CREATED = 0;
    static final int PHASE_INITIALIZED = 1;
    static final int PHASE_MSG1_SENT = 2;
    static final int PHASE_MSG2_READ = 3;
    static final int PHASE_MSG3_SENT = 4;
    static final int PHASE_SPLIT = 5;
    static final int PHASE_DEAD = 6;

    private static final byte[] ALL_ZEROS_32 = new byte[32];

    // DER prefixes: PKCS#8 (RFC 8410) for an X25519 private key, SPKI for a public key.
    private static final byte[] PKCS8_PREFIX = {
            0x30, 0x2E, 0x02, 0x01, 0x00, 0x30, 0x05, 0x06, 0x03, 0x2B, 0x65, 0x6E, 0x04, 0x22, 0x04, 0x20};
    private static final byte[] SPKI_PREFIX = {
            0x30, 0x2A, 0x30, 0x05, 0x06, 0x03, 0x2B, 0x65, 0x6E, 0x03, 0x21, 0x00};

    private Xx() {
    }

    // ---- low-order points ----

    private static byte[] tailPoint(int firstByte) {
        byte[] p = new byte[32];
        p[0] = (byte) firstByte;
        Arrays.fill(p, 1, 31, (byte) 0xFF);
        p[31] = 0x7F;
        return p;
    }

    private static byte[][] buildLowOrderPoints() {
        byte[] one = new byte[32];
        one[0] = 1;
        return new byte[][]{
                new byte[32],
                one,
                {(byte) 0xE0, (byte) 0xEB, 0x7A, 0x7C, 0x3B, 0x41, (byte) 0xB8, (byte) 0xAE,
                        0x16, 0x56, (byte) 0xE3, (byte) 0xFA, (byte) 0xF1, (byte) 0x9F, (byte) 0xC4, 0x6A,
                        (byte) 0xDA, 0x09, (byte) 0x8D, (byte) 0xEB, (byte) 0x9C, 0x32, (byte) 0xB1, (byte) 0xFD,
                        (byte) 0x86, 0x62, 0x05, 0x16, 0x5F, 0x49, (byte) 0xB8, 0x00},
                {0x5F, (byte) 0x9C, (byte) 0x95, (byte) 0xBC, (byte) 0xA3, 0x50, (byte) 0x8C, 0x24,
                        (byte) 0xB1, (byte) 0xD0, (byte) 0xB1, 0x55, (byte) 0x9C, (byte) 0x83, (byte) 0xEF, 0x5B,
                        0x04, 0x44, 0x5C, (byte) 0xC4, 0x58, 0x1C, (byte) 0x8E, (byte) 0x86,
                        (byte) 0xD8, 0x22, 0x4E, (byte) 0xDD, (byte) 0xD0, (byte) 0x9F, 0x11, 0x57},
                tailPoint(0xEC),
                tailPoint(0xED),
                tailPoint(0xEE),
        };
    }

    private static final byte[][] LOW_ORDER_POINTS = buildLowOrderPoints();

    /** The X25519 low-order public keys the reference rejects explicitly (deep copies). */
    public static List<byte[]> lowOrderPoints() {
        List<byte[]> out = new ArrayList<>(LOW_ORDER_POINTS.length);
        for (byte[] p : LOW_ORDER_POINTS) {
            out.add(p.clone());
        }
        return out;
    }

    // ---- HMAC / HKDF (Noise flavour) ----

    static byte[] hmacSHA256(byte[] key, byte[] data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data == null ? new byte[0] : data);
        } catch (GeneralSecurityException e) {
            throw new MuseGadgetException("hmac-sha256 failed", e);
        }
    }

    static byte[][] hkdfNoise(byte[] chainingKey, byte[] inputKeyMaterial, int numOutputs) {
        if (numOutputs != 2 && numOutputs != 3) {
            throw new MuseGadgetException("hkdf supports 2 or 3 outputs");
        }
        byte[] ikm = inputKeyMaterial == null ? new byte[0] : inputKeyMaterial;
        byte[] tempKey = hmacSHA256(chainingKey, ikm);
        byte[] output1 = hmacSHA256(tempKey, new byte[]{0x01});
        byte[] output2 = hmacSHA256(tempKey, concat(output1, new byte[]{0x02}));
        if (numOutputs == 2) {
            return new byte[][]{output1, output2};
        }
        byte[] output3 = hmacSHA256(tempKey, concat(output2, new byte[]{0x03}));
        return new byte[][]{output1, output2, output3};
    }

    static byte[] concat(byte[] a, byte[] b) {
        byte[] out = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    /**
     * Builds the 12-byte AES-GCM IV for a nonce: four zero bytes and the
     * nonce as an 8-byte big-endian integer (the reference's layout;
     * Go: BuildNonceIV).
     */
    public static byte[] buildNonceIV(long nonce) {
        byte[] iv = new byte[12];
        for (int i = 0; i < 8; i++) {
            iv[11 - i] = (byte) (nonce >>> (8 * i));
        }
        return iv;
    }

    // ---- X25519 ----

    /** An X25519 key pair: the JDK private key object plus raw wire bytes. */
    public static final class X25519KeyPair {
        private final PrivateKey privateKey;
        private final byte[] publicBytes;
        private final byte[] privateBytes;

        public X25519KeyPair(PrivateKey privateKey, byte[] publicBytes, byte[] privateBytes) {
            this.privateKey = privateKey;
            this.publicBytes = publicBytes == null ? null : publicBytes.clone();
            this.privateBytes = privateBytes == null ? null : privateBytes.clone();
        }

        public PrivateKey privateKey() {
            return privateKey;
        }

        public byte[] publicBytes() {
            return publicBytes == null ? null : publicBytes.clone();
        }

        /** The raw 32-byte private scalar, when known. */
        public byte[] privateBytes() {
            return privateBytes == null ? null : privateBytes.clone();
        }
    }

    /** Source of fresh X25519 key pairs; replaceable in tests for deterministic keys. */
    public interface KeyPairGenerator {
        X25519KeyPair generate();
    }

    private static volatile KeyPairGenerator keyPairGenerator = Xx::generateRandomKeyPair;

    public static void setKeyPairGenerator(KeyPairGenerator generator) {
        keyPairGenerator = generator == null ? Xx::generateRandomKeyPair : generator;
    }

    public static void resetKeyPairGenerator() {
        keyPairGenerator = Xx::generateRandomKeyPair;
    }

    static X25519KeyPair generateKeyPair() {
        return keyPairGenerator.generate();
    }

    private static X25519KeyPair generateRandomKeyPair() {
        try {
            java.security.KeyPair kp = java.security.KeyPairGenerator.getInstance("X25519").generateKeyPair();
            byte[] pubEncoded = kp.getPublic().getEncoded();
            byte[] pub = Arrays.copyOfRange(pubEncoded, pubEncoded.length - DH_KEY_LEN, pubEncoded.length);
            byte[] priv = null;
            byte[] privEncoded = kp.getPrivate().getEncoded();
            if (privEncoded != null && privEncoded.length >= DH_KEY_LEN) {
                priv = Arrays.copyOfRange(privEncoded, privEncoded.length - DH_KEY_LEN, privEncoded.length);
            }
            return new X25519KeyPair(kp.getPrivate(), pub, priv);
        } catch (GeneralSecurityException e) {
            throw new MuseGadgetException("x25519: key generation failed", e);
        }
    }

    /** Builds a key pair from a raw 32-byte private scalar (public key = X25519(scalar, basepoint)). */
    public static X25519KeyPair keyPairFromPrivate(byte[] scalar) {
        PrivateKey priv = privateKeyFromScalar(scalar);
        byte[] base = new byte[32];
        base[0] = 9;
        byte[] pub = dhRaw(priv, publicKeyFromRaw(base));
        return new X25519KeyPair(priv, pub, scalar.clone());
    }

    private static PrivateKey privateKeyFromScalar(byte[] scalar) {
        if (scalar == null || scalar.length != DH_KEY_LEN) {
            throw new ProtocolError("x25519: invalid private key length");
        }
        try {
            return KeyFactory.getInstance("X25519")
                    .generatePrivate(new PKCS8EncodedKeySpec(concat(PKCS8_PREFIX, scalar)));
        } catch (GeneralSecurityException e) {
            throw new ProtocolError("x25519: invalid private key", e);
        }
    }

    private static PublicKey publicKeyFromRaw(byte[] raw) {
        try {
            return KeyFactory.getInstance("X25519")
                    .generatePublic(new X509EncodedKeySpec(concat(SPKI_PREFIX, raw)));
        } catch (GeneralSecurityException e) {
            throw new ProtocolError("x25519: invalid public key", e);
        }
    }

    private static byte[] dhRaw(PrivateKey priv, PublicKey pub) {
        try {
            KeyAgreement ka = KeyAgreement.getInstance("X25519");
            ka.init(priv);
            ka.doPhase(pub, true);
            return ka.generateSecret();
        } catch (GeneralSecurityException e) {
            throw new ProtocolError("x25519: DH failed", e);
        }
    }

    /** X25519 DH from raw private scalar bytes (Go: x25519DH over the ecdh key). */
    public static byte[] x25519DH(byte[] privateScalar, byte[] publicKeyBytes) {
        return x25519DH(privateKeyFromScalar(privateScalar), publicKeyBytes);
    }

    static byte[] x25519DH(PrivateKey privateKey, byte[] publicKeyBytes) {
        if (publicKeyBytes == null || publicKeyBytes.length != DH_KEY_LEN) {
            throw new ProtocolError("x25519: invalid public key length");
        }
        for (byte[] lowOrder : LOW_ORDER_POINTS) {
            if (MessageDigest.isEqual(publicKeyBytes, lowOrder)) {
                throw new ProtocolError("x25519: rejected low-order public key");
            }
        }
        byte[] shared = dhRaw(privateKey, publicKeyFromRaw(publicKeyBytes));
        if (MessageDigest.isEqual(shared, ALL_ZEROS_32)) {
            throw new ProtocolError("x25519: DH produced all-zeros output");
        }
        return shared;
    }

    // ---- Symmetric state ----

    static void requirePhase(int actual, int expected, String method) {
        if (actual == PHASE_DEAD) {
            throw new ProtocolError("NoiseXX: " + method + " called on dead handshake");
        }
        if (actual != expected) {
            throw new ProtocolError("NoiseXX: " + method + " called in wrong phase (expected "
                    + expected + ", got " + actual + ")");
        }
    }

    /** The Noise symmetric state (Go: symmetricState). */
    static final class SymmetricState {
        byte[] ck = new byte[32];
        byte[] h = new byte[32];
        CipherState cipher = new CipherState();

        void initialize() {
            byte[] padded = new byte[32];
            System.arraycopy(PROTOCOL_NAME, 0, padded, 0, Math.min(32, PROTOCOL_NAME.length));
            h = padded;
            ck = padded.clone();
            mixHash(null);
        }

        void mixHash(byte[] data) {
            try {
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                md.update(h);
                if (data != null) {
                    md.update(data);
                }
                h = md.digest();
            } catch (GeneralSecurityException e) {
                throw new MuseGadgetException("sha-256 failed", e);
            }
        }

        void mixKey(byte[] inputKeyMaterial) {
            byte[][] outputs = hkdfNoise(ck, inputKeyMaterial, 2);
            ck = outputs[0];
            cipher = new CipherState();
            cipher.initializeKey(outputs[1]);
        }

        byte[] encryptAndHash(byte[] plaintext) {
            byte[] ciphertext = cipher.encryptWithAD(h, plaintext);
            mixHash(ciphertext);
            return ciphertext;
        }

        byte[] decryptAndHash(byte[] ciphertext) {
            byte[] plaintext = cipher.decryptWithAD(h, ciphertext);
            mixHash(ciphertext);
            return plaintext;
        }

        /** Returns the (c1, c2) transport cipher states, in split order. */
        CipherState[] split() {
            byte[][] outputs = hkdfNoise(ck, null, 2);
            ck = new byte[32];
            h = new byte[32];
            CipherState c1 = new CipherState();
            c1.initializeKey(outputs[0]);
            CipherState c2 = new CipherState();
            c2.initializeKey(outputs[1]);
            return new CipherState[]{c1, c2};
        }

        byte[] handshakeHash() {
            return h.clone();
        }
    }
}
