package musegadget.tests;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

import musegadget.MuseGadgetException;
import musegadget.config.Config;
import musegadget.identity.Identity;

/** Port of the Go identity tests. */
public final class IdentityTest {
    private IdentityTest() {
    }

    public static void runAll() {
        loadOrCreateShape();
        generateMACDeterministic();
        loadOrCreateWithInjectedRandom();
        malformedStoredIdentityIsReminted();
    }

    private static void loadOrCreateShape() {
        Path dir = tempDir();
        try {
            String d = dir.toString();
            Identity id = Identity.loadOrCreate(d);
            String[] parts = id.mac.split(":");
            Check.eq(6, parts.length, "mac parts: " + id.mac);
            int first = parseOctet(parts[0]);
            // Locally administered, unicast: the low two bits are forced to 0b10.
            Check.eq(0x02, first & 0x03,
                    "first octet not locally-administered unicast: " + parts[0]);
            Check.eq("homelink-" + id.suffix(), id.nodeID(), "node id");
            Check.eq("hatch-link:" + id.mac, id.deviceID(), "device id");
            Check.eq("MuseGadget" + id.suffix().toUpperCase(Locale.ROOT), id.bleName(),
                    "ble name");
            Check.eq(6, id.suffix().length(), "suffix length");
            Identity again = Identity.loadOrCreate(d);
            Check.eq(id, again, "identity changed across loads");
        } finally {
            deleteTree(dir);
        }
    }

    private static void generateMACDeterministic() {
        // 0xff has its low two bits forced to 0b10, giving 0xfe.
        String mac = Identity.generateMAC(
                n -> new byte[] {(byte) 0xff, 0x11, 0x22, 0x33, 0x44, 0x55});
        Check.eq("fe:11:22:33:44:55", mac, "generated mac forces bits");
        boolean threw = false;
        try {
            Identity.generateMAC(n -> new byte[5]);
        } catch (MuseGadgetException e) {
            threw = true;
        }
        Check.isTrue(threw, "short random source accepted");
    }

    private static void loadOrCreateWithInjectedRandom() {
        Path dir = tempDir();
        try {
            String d = dir.toString();
            Identity.RandomBytes fixed =
                    n -> new byte[] {0x00, (byte) 0xab, (byte) 0xcd, (byte) 0xef, 0x12, 0x34};
            Identity id = Identity.loadOrCreateWith(d, fixed);
            // 0x00 -> (0x00 & 0xfc) | 0x02 = 0x02.
            Check.eq("02:ab:cd:ef:12:34", id.mac, "minted mac");
            Check.eq("ef1234", id.suffix(), "suffix");
            Check.eq("homelink-ef1234", id.nodeID(), "node id from injected mac");
            Check.eq("MuseGadgetEF1234", id.bleName(), "ble name from injected mac");
            // A stored identity wins over a different random source.
            Identity again = Identity.loadOrCreateWith(d,
                    n -> new byte[] {0x7e, 0x7e, 0x7e, 0x7e, 0x7e, 0x7e});
            Check.eq(id, again, "stored identity not reused");
        } finally {
            deleteTree(dir);
        }
    }

    private static void malformedStoredIdentityIsReminted() {
        Path dir = tempDir();
        try {
            String d = dir.toString();
            Map<String, Object> bogus = new LinkedHashMap<>();
            bogus.put("mac", "not-a-mac");
            Config.saveJSON(Config.IDENTITY_FILE, bogus, d);
            Identity id = Identity.loadOrCreateWith(d,
                    n -> new byte[] {0x10, 0x20, 0x30, 0x40, 0x50, 0x60});
            // 0x10 -> (0x10 & 0xfc) | 0x02 = 0x12.
            Check.eq("12:20:30:40:50:60", id.mac, "reminted mac");
            Check.eq(id, Identity.loadOrCreate(d), "reminted identity persisted");
        } finally {
            deleteTree(dir);
        }
    }

    private static int parseOctet(String s) {
        int value = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            value *= 16;
            if (c >= '0' && c <= '9') {
                value += c - '0';
            } else if (c >= 'a' && c <= 'f') {
                value += c - 'a' + 10;
            } else {
                throw new AssertionError("bad hex octet: " + s);
            }
        }
        return value;
    }

    private static Path tempDir() {
        try {
            return Files.createTempDirectory("musegadget-identity-test");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void deleteTree(Path root) {
        if (root == null || !Files.exists(root)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(root)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // Test cleanup only.
                }
            });
        } catch (IOException ignored) {
            // Test cleanup only.
        }
    }
}
