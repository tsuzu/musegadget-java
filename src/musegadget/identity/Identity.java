package musegadget.identity;

import java.security.SecureRandom;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

import musegadget.MuseGadgetException;
import musegadget.config.Config;
import musegadget.wirejson.WireJson;

/**
 * A stable, random, locally administered MAC-shaped identity, generated once
 * and kept across upgrades and unpairing. Mirrors the Go port's identity
 * package (which mirrors musegadget.identity in Python).
 */
public final class Identity {
    public static final String NODE_ID_PREFIX = "homelink-";
    public static final String BLE_NAME_PREFIX = "MuseGadget";

    // Go-name aliases for the constants above.
    public static final String NodeIDPrefix = NODE_ID_PREFIX;
    public static final String BLENamePrefix = BLE_NAME_PREFIX;

    private static final Pattern MAC_RE =
            Pattern.compile("\\A[0-9a-f]{2}(:[0-9a-f]{2}){5}\\z");

    /** Injectable random source: {@code get(n)} returns n random bytes. */
    @FunctionalInterface
    public interface RandomBytes {
        byte[] get(int n);
    }

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private static byte[] secureRandomBytes(int n) {
        byte[] b = new byte[n];
        SECURE_RANDOM.nextBytes(b);
        return b;
    }

    /** The device's MAC-shaped identity (JSON key "mac"). */
    public final String mac;

    public Identity(String mac) {
        this.mac = mac;
    }

    /** The last six hex digits of the MAC. */
    public String suffix() {
        String flat = mac.replace(":", "");
        if (flat.length() > 6) {
            return flat.substring(flat.length() - 6);
        }
        return flat;
    }

    /** "homelink-" plus the suffix. */
    public String nodeID() {
        return NODE_ID_PREFIX + suffix();
    }

    /** "hatch-link:" plus the MAC. */
    public String deviceID() {
        return "hatch-link:" + mac;
    }

    /**
     * "MuseGadget" plus the uppercased suffix, with no separator: the apps
     * compare the text after the prefix with the text after "homelink-" in
     * the node id.
     */
    public String bleName() {
        return BLE_NAME_PREFIX + suffix().toUpperCase(Locale.ROOT);
    }

    /**
     * Makes a random unicast, locally administered MAC using randomBytes
     * (a secure random source when null).
     */
    public static String generateMAC(RandomBytes randomBytes) {
        if (randomBytes == null) {
            randomBytes = Identity::secureRandomBytes;
        }
        byte[] octets = randomBytes.get(6);
        if (octets == null || octets.length != 6) {
            int got = octets == null ? 0 : octets.length;
            throw new MuseGadgetException(
                    "identity: random source returned " + got + " bytes, want 6");
        }
        octets = Arrays.copyOf(octets, octets.length);
        octets[0] = (byte) ((octets[0] & 0xFC) | 0x02);
        StringBuilder sb = new StringBuilder(17);
        for (int i = 0; i < octets.length; i++) {
            if (i > 0) {
                sb.append(':');
            }
            int b = octets[i] & 0xFF;
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    /**
     * Reads identity.json from directory (the state dir when null/empty),
     * minting and persisting a fresh identity when the stored one is missing
     * or malformed. A permission error reading the stored file is thrown
     * rather than minting over it.
     */
    public static Identity loadOrCreate(String directory) {
        return loadOrCreateWith(directory, null);
    }

    /** LoadOrCreate with an injectable random source. */
    public static Identity loadOrCreateWith(String directory, RandomBytes randomBytes) {
        Map<String, Object> stored = Config.loadJSON(Config.IDENTITY_FILE, directory);
        if (stored != null) {
            String mac = WireJson.asString(stored.get("mac"));
            if (mac != null && MAC_RE.matcher(mac).matches()) {
                return new Identity(mac);
            }
        }
        String mac = generateMAC(randomBytes);
        Identity id = new Identity(mac);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("mac", mac);
        Config.saveJSON(Config.IDENTITY_FILE, data, directory);
        return id;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof Identity id && Objects.equals(mac, id.mac);
    }

    @Override
    public int hashCode() {
        return Objects.hashCode(mac);
    }

    @Override
    public String toString() {
        return "Identity{mac=" + mac + "}";
    }
}
