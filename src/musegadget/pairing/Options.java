package musegadget.pairing;

import java.security.KeyPair;
import java.util.function.DoubleSupplier;
import java.util.function.IntFunction;
import java.util.function.Supplier;

/**
 * Configuration for a {@link Session}, mirroring Go's pairing.Options.
 * The function fields exist so tests can fix the clock, the device key and
 * the nonce, as the reference tests do. Any of them may be null, in which
 * case the session uses the system default (monotonic clock, a fresh
 * secp256r1 key pair, secure random bytes).
 */
public final class Options {
    public String nodeId;
    public String deviceId;
    public String mac;
    public String firmwareVersion;
    public String sdkToken;
    /** Monotonic seconds (Go: {@code Clock func() float64}). */
    public DoubleSupplier clock;
    /** Device key generator (Go: {@code GenerateKey}). */
    public Supplier<KeyPair> generateKey;
    /** Random byte source (Go: {@code RandomBytes}). */
    public IntFunction<byte[]> randomBytes;

    public Options() {
    }

    public Options(String nodeId, String deviceId, String mac, String firmwareVersion,
                   String sdkToken, DoubleSupplier clock,
                   Supplier<KeyPair> generateKey, IntFunction<byte[]> randomBytes) {
        this.nodeId = nodeId;
        this.deviceId = deviceId;
        this.mac = mac;
        this.firmwareVersion = firmwareVersion;
        this.sdkToken = sdkToken;
        this.clock = clock;
        this.generateKey = generateKey;
        this.randomBytes = randomBytes;
    }
}
