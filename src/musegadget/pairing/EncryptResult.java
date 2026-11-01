package musegadget.pairing;

import musegadget.wirejson.Obj;

/**
 * Result of {@link Session#encryptJSON} / {@link Session#encryptStatus},
 * mirroring Go's (wirejson.Obj, bool) return: {@code envelope} is null when
 * {@code ok} is false.
 */
public final class EncryptResult {
    public final Obj envelope;
    public final boolean ok;

    public EncryptResult(Obj envelope, boolean ok) {
        this.envelope = envelope;
        this.ok = ok;
    }
}
