package musegadget.noise;

import java.security.GeneralSecurityException;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import musegadget.MuseGadgetException;

/**
 * A Noise cipher state: AES-256-GCM with a counter nonce (Go: CipherState).
 * The nonce IV uses the reference's big-endian layout (see
 * {@link Xx#buildNonceIV}). Any failure poisons the state, as in the
 * reference. An unkeyed state passes plaintext through unchanged.
 */
public final class CipherState {
    private byte[] key;
    private boolean keyed;
    private long nonce;
    private boolean poisoned;

    /** Creates an unkeyed state (encryption is a passthrough). */
    public CipherState() {
    }

    private void assertAlive() {
        if (poisoned) {
            throw new ProtocolError("CipherState: poisoned after prior failure");
        }
    }

    /** Keys the state with a 32-byte key and resets the nonce. */
    public synchronized void initializeKey(byte[] newKey) {
        assertAlive();
        if (newKey == null || newKey.length != 32) {
            throw new ProtocolError("CipherState: AES-GCM key must be 32 bytes");
        }
        try {
            // Validate the key material once, as Go's aes.NewCipher/NewGCM does.
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(newKey, "AES"),
                    new GCMParameterSpec(128, Xx.buildNonceIV(0)));
        } catch (GeneralSecurityException e) {
            throw new MuseGadgetException("CipherState: AES-GCM init failed", e);
        }
        this.key = newKey.clone();
        this.keyed = true;
        this.nonce = 0;
    }

    /** Reports whether the state is keyed. */
    public synchronized boolean hasKey() {
        return keyed;
    }

    private long nextNonce() {
        if (nonce >= Xx.MAX_SAFE_NONCE) {
            poisoned = true;
            throw new ProtocolError("CipherState: nonce exhausted");
        }
        return nonce++;
    }

    private Cipher newCipher(int mode, long nonceValue) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, new SecretKeySpec(key, "AES"),
                new GCMParameterSpec(128, Xx.buildNonceIV(nonceValue)));
        return cipher;
    }

    /** Encrypts with additional data; unkeyed states pass through. */
    public synchronized byte[] encryptWithAD(byte[] ad, byte[] plaintext) {
        assertAlive();
        byte[] pt = plaintext == null ? new byte[0] : plaintext;
        if (!keyed) {
            return pt.clone();
        }
        long n = nextNonce();
        try {
            Cipher cipher = newCipher(Cipher.ENCRYPT_MODE, n);
            if (ad != null && ad.length > 0) {
                cipher.updateAAD(ad);
            }
            return cipher.doFinal(pt);
        } catch (GeneralSecurityException e) {
            throw new MuseGadgetException("CipherState: encrypt failed", e);
        }
    }

    /** Decrypts with additional data; unkeyed states pass through. */
    public synchronized byte[] decryptWithAD(byte[] ad, byte[] ciphertext) {
        assertAlive();
        byte[] ct = ciphertext == null ? new byte[0] : ciphertext;
        if (!keyed) {
            return ct.clone();
        }
        long n = nextNonce();
        try {
            Cipher cipher = newCipher(Cipher.DECRYPT_MODE, n);
            if (ad != null && ad.length > 0) {
                cipher.updateAAD(ad);
            }
            return cipher.doFinal(ct);
        } catch (GeneralSecurityException e) {
            poisoned = true;
            throw new ProtocolError("CipherState: decrypt failed", e);
        }
    }
}
