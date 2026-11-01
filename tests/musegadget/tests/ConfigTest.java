package musegadget.tests;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import musegadget.MuseGadgetException;
import musegadget.config.Config;
import musegadget.wirejson.WireJson;

/** Port of the Go config tests. */
public final class ConfigTest {
    private ConfigTest() {
    }

    public static void runAll() {
        sdkTokenValidation();
        sdkTokenFromFile();
        jsonRoundTrip();
    }

    private static void sdkTokenValidation() {
        String valid = "mgst_" + "a".repeat(42) + "A";
        Check.isTrue(Config.validSDKToken(valid), "well-formed token rejected");
        String[] bad = {"", "mgst_short", "mgst_" + "a".repeat(42) + "B",
                "xxxx_" + "a".repeat(42) + "A"};
        for (String token : bad) {
            Check.isFalse(Config.validSDKToken(token), "token accepted: " + token);
        }
        Check.isFalse(Config.validSDKToken(null), "null token accepted");
        Check.eq(valid.substring(0, 12), Config.sdkTokenHint(valid), "hint");
        Check.eq("none", Config.sdkTokenHint(""), "empty hint");
        Check.eq("none", Config.sdkTokenHint(null), "null hint");
        Check.eq("short", Config.sdkTokenHint("short"), "short hint kept whole");
    }

    private static void sdkTokenFromFile() {
        String env = System.getenv(Config.SDK_TOKEN_ENV);
        if (env != null && !env.isEmpty()) {
            // The environment wins over the file in sdkToken(); the file
            // cases cannot be isolated in this process.
            return;
        }
        Path dir = tempDir();
        try {
            String d = dir.toString();
            Check.eq("", Config.sdkToken(d), "missing token file reads as empty");
            String valid = "mgst_" + "a".repeat(42) + "A";
            write(dir.resolve(Config.SDK_TOKEN_FILE), "  " + valid + "\n");
            Check.eq(valid, Config.sdkToken(d), "token from file, trimmed");
            write(dir.resolve(Config.SDK_TOKEN_FILE), "not-a-token");
            boolean threw = false;
            try {
                Config.sdkToken(d);
            } catch (MuseGadgetException e) {
                threw = true;
                Check.eq("the SDK token is not valid; copy it again from gadgets.muse.ai",
                        e.getMessage(), "invalid token message");
            }
            Check.isTrue(threw, "invalid token from file rejected");
        } finally {
            deleteTree(dir);
        }
    }

    private static void jsonRoundTrip() {
        Path dir = tempDir();
        try {
            String d = dir.toString();
            Check.isNull(Config.loadJSON(Config.PAIRING_FILE, d), "missing file loads null");

            Map<String, Object> data = new LinkedHashMap<>();
            data.put("access_token", "x");
            data.put("n", 3L);
            Config.saveJSON(Config.PAIRING_FILE, data, d);

            Set<PosixFilePermission> perms =
                    Files.getPosixFilePermissions(dir.resolve(Config.PAIRING_FILE));
            Check.eq(Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                    perms, "pairing file mode 0600");

            Map<String, Object> loaded = Config.loadJSON(Config.PAIRING_FILE, d);
            Check.notNull(loaded, "loaded pairing");
            Check.eq("x", WireJson.asString(loaded.get("access_token")), "loaded access_token");
            Check.eq(3L, WireJson.asInt64(loaded.get("n")), "loaded n");

            Config.deleteJSON(Config.PAIRING_FILE, d);
            Check.isNull(Config.loadJSON(Config.PAIRING_FILE, d),
                    "pairing still present after delete");
            // Deleting a missing file is not an error.
            Config.deleteJSON(Config.PAIRING_FILE, d);

            // A non-object file loads as null, not an error.
            write(dir.resolve(Config.PAIRING_FILE), "[1,2]");
            Check.isNull(Config.loadJSON(Config.PAIRING_FILE, d), "non-object load");

            // A corrupt file loads as null, not an error.
            write(dir.resolve(Config.PAIRING_FILE), "{not json");
            Check.isNull(Config.loadJSON(Config.PAIRING_FILE, d), "corrupt load");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } finally {
            deleteTree(dir);
        }
    }

    private static Path tempDir() {
        try {
            return Files.createTempDirectory("musegadget-config-test");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void write(Path path, String content) {
        try {
            Files.write(path, content.getBytes(StandardCharsets.UTF_8));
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
