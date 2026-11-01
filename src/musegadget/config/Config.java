package musegadget.config;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

import musegadget.MuseGadgetException;
import musegadget.wirejson.Obj;
import musegadget.wirejson.WireJson;

/**
 * Persistent device state in a state directory (identity.json, pairing.json,
 * sdk_token), written atomically with owner-only permissions. Mirrors the Go
 * port's config package (which mirrors musegadget.config in Python).
 *
 * <p>Go {@code (value, error)} returns are expressed as: a {@code null}
 * return where Go yields {@code (nil, nil)}, and {@link MuseGadgetException}
 * where Go returns a non-nil error.
 */
public final class Config {
    private Config() {
    }

    public static final String STATE_DIR_ENV = "MUSEGADGET_STATE_DIR";
    public static final String SOCKET_ENV = "MUSEGADGET_SOCKET";
    public static final String COMMANDS_DIR_ENV = "MUSEGADGET_COMMANDS_DIR";
    public static final String SDK_TOKEN_ENV = "MUSEGADGET_SDK_TOKEN";

    public static final String DEFAULT_SOCKET = "/run/musegadget/musegadget.sock";
    public static final String DEFAULT_STATE_DIR = "/var/lib/musegadget";
    public static final String DEFAULT_COMMANDS_DIR = "/etc/musegadget/commands.d";

    public static final String IDENTITY_FILE = "identity.json";
    public static final String PAIRING_FILE = "pairing.json";
    public static final String SDK_TOKEN_FILE = "sdk_token";

    // Go-name aliases for the constants above, kept for parity with the
    // reference implementations.
    public static final String StateDirEnv = STATE_DIR_ENV;
    public static final String SocketEnv = SOCKET_ENV;
    public static final String CommandsDirEnv = COMMANDS_DIR_ENV;
    public static final String SDKTokenEnv = SDK_TOKEN_ENV;
    public static final String DefaultSocket = DEFAULT_SOCKET;
    public static final String DefaultStateDir = DEFAULT_STATE_DIR;
    public static final String DefaultCommandsDir = DEFAULT_COMMANDS_DIR;
    public static final String IdentityFile = IDENTITY_FILE;
    public static final String PairingFile = PAIRING_FILE;
    public static final String SDKTokenFile = SDK_TOKEN_FILE;

    /** mgst_ plus 43 canonical base64url characters, as issued by gadgets.muse.ai. */
    private static final Pattern SDK_TOKEN_RE =
            Pattern.compile("\\Amgst_[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]\\z");

    /** $MUSEGADGET_STATE_DIR or /var/lib/musegadget. */
    public static String stateDir() {
        String dir = System.getenv(STATE_DIR_ENV);
        if (dir != null && !dir.isEmpty()) {
            return dir;
        }
        return DEFAULT_STATE_DIR;
    }

    /** $MUSEGADGET_SOCKET or /run/musegadget/musegadget.sock. */
    public static String socketPath() {
        String path = System.getenv(SOCKET_ENV);
        if (path != null && !path.isEmpty()) {
            return path;
        }
        return DEFAULT_SOCKET;
    }

    /** $MUSEGADGET_COMMANDS_DIR or /etc/musegadget/commands.d. */
    public static String commandsDir() {
        String dir = System.getenv(COMMANDS_DIR_ENV);
        if (dir != null && !dir.isEmpty()) {
            return dir;
        }
        return DEFAULT_COMMANDS_DIR;
    }

    private static String resolveDir(String directory) {
        if (directory != null && !directory.isEmpty()) {
            return directory;
        }
        return stateDir();
    }

    /**
     * The SDK token from $MUSEGADGET_SDK_TOKEN or the state dir's sdk_token
     * file, or "" when there is none. Throws {@link MuseGadgetException} for
     * a token that gadgets.muse.ai could not have issued.
     */
    public static String sdkToken(String directory) {
        String token = System.getenv(SDK_TOKEN_ENV);
        if (token == null || token.isEmpty()) {
            byte[] data;
            try {
                data = Files.readAllBytes(Path.of(resolveDir(directory), SDK_TOKEN_FILE));
            } catch (IOException | RuntimeException e) {
                return "";
            }
            token = new String(data, StandardCharsets.UTF_8);
        }
        token = token.strip();
        if (token.isEmpty()) {
            return "";
        }
        if (!SDK_TOKEN_RE.matcher(token).matches()) {
            throw new MuseGadgetException(
                    "the SDK token is not valid; copy it again from gadgets.muse.ai");
        }
        return token;
    }

    /** The part of an SDK token gadgets.muse.ai shows, or "none". */
    public static String sdkTokenHint(String token) {
        if (token == null || token.isEmpty()) {
            return "none";
        }
        if (token.length() > 12) {
            return token.substring(0, 12);
        }
        return token;
    }

    /** Whether token has the issued shape. */
    public static boolean validSDKToken(String token) {
        return token != null && SDK_TOKEN_RE.matcher(token).matches();
    }

    /**
     * Reads a JSON object from the state dir. A missing or corrupt file
     * yields null; a permission error is thrown, since minting fresh state
     * over an unreadable file would silently orphan the real one.
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> loadJSON(String name, String directory) {
        byte[] data;
        try {
            data = Files.readAllBytes(Path.of(resolveDir(directory), name));
        } catch (AccessDeniedException e) {
            throw new MuseGadgetException(e.getMessage(), e);
        } catch (IOException | RuntimeException e) {
            return null;
        }
        Object value;
        try {
            value = WireJson.decode(data);
        } catch (RuntimeException e) {
            return null;
        }
        if (!(value instanceof Map)) {
            return null;
        }
        return (Map<String, Object>) value;
    }

    /**
     * Atomically writes data as indented JSON, readable only by the owner.
     * A crash leaves either the old file or the new one.
     */
    public static void saveJSON(String name, Map<String, Object> data, String directory) {
        Path dir = Path.of(resolveDir(directory));
        boolean dirExisted = Files.exists(dir);
        try {
            Files.createDirectories(dir);
            if (!dirExisted) {
                // MkdirAll(dir, 0700) in Go: only a directory we just created
                // gets the owner-only mode; an existing one keeps its own.
                try {
                    Files.setPosixFilePermissions(dir,
                            PosixFilePermissions.fromString("rwx------"));
                } catch (IOException | RuntimeException ignored) {
                    // Best effort on non-POSIX filesystems.
                }
            }
        } catch (IOException e) {
            throw new MuseGadgetException(e.getMessage(), e);
        }
        Path path = dir.resolve(name);
        Path tmp = Path.of(path + ".tmp");
        byte[] encoded = encodeIndent(data).getBytes(StandardCharsets.UTF_8);
        boolean tmpExisted = Files.exists(tmp);
        try {
            EnumSet<StandardOpenOption> options = EnumSet.of(StandardOpenOption.WRITE,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            FileChannel channel;
            if (!tmpExisted && isPosix(tmp)) {
                Set<PosixFilePermission> perms = PosixFilePermissions.fromString("rw-------");
                channel = FileChannel.open(tmp, options,
                        PosixFilePermissions.asFileAttribute(perms));
            } else {
                channel = FileChannel.open(tmp, options);
            }
            try (channel) {
                ByteBuffer buf = ByteBuffer.wrap(encoded);
                while (buf.hasRemaining()) {
                    channel.write(buf);
                }
                channel.force(true);
            }
            try {
                Files.move(tmp, path, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            throw new MuseGadgetException(e.getMessage(), e);
        }
    }

    /** Removes a state file, ignoring a missing one. */
    public static void deleteJSON(String name, String directory) {
        try {
            Files.deleteIfExists(Path.of(resolveDir(directory), name));
        } catch (IOException e) {
            throw new MuseGadgetException("delete " + name + ": " + e.getMessage(), e);
        }
    }

    private static boolean isPosix(Path path) {
        try {
            return path.getFileSystem().supportedFileAttributeViews().contains("posix");
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * Indented encoding in the shape of Go's json.MarshalIndent(v, "", "  ")
     * (the on-disk format of the reference ports): map keys sorted, two-space
     * indent, no trailing newline. Scalar values go through
     * {@link WireJson#marshal} so string/number escaping stays consistent
     * with the rest of the port; {@link Obj} keeps insertion order.
     */
    private static String encodeIndent(Object v) {
        StringBuilder sb = new StringBuilder();
        encodeIndent(sb, v, 0);
        return sb.toString();
    }

    private static void encodeIndent(StringBuilder sb, Object v, int depth) {
        if (v instanceof Obj o) {
            if (o.size() == 0) {
                sb.append("{}");
                return;
            }
            sb.append('{');
            boolean first = true;
            for (Obj.Pair p : o) {
                if (!first) {
                    sb.append(',');
                }
                first = false;
                newlineIndent(sb, depth + 1);
                sb.append(new String(WireJson.marshal(p.key), StandardCharsets.UTF_8));
                sb.append(": ");
                encodeIndent(sb, p.value, depth + 1);
            }
            newlineIndent(sb, depth);
            sb.append('}');
        } else if (v instanceof Map<?, ?> m) {
            if (m.isEmpty()) {
                sb.append("{}");
                return;
            }
            TreeMap<String, Object> sorted = new TreeMap<>();
            for (Map.Entry<?, ?> e : m.entrySet()) {
                sorted.put((String) e.getKey(), e.getValue());
            }
            sb.append('{');
            boolean first = true;
            for (Map.Entry<String, Object> e : sorted.entrySet()) {
                if (!first) {
                    sb.append(',');
                }
                first = false;
                newlineIndent(sb, depth + 1);
                sb.append(new String(WireJson.marshal(e.getKey()), StandardCharsets.UTF_8));
                sb.append(": ");
                encodeIndent(sb, e.getValue(), depth + 1);
            }
            newlineIndent(sb, depth);
            sb.append('}');
        } else if (v instanceof List<?> list) {
            if (list.isEmpty()) {
                sb.append("[]");
                return;
            }
            sb.append('[');
            boolean first = true;
            for (Object item : list) {
                if (!first) {
                    sb.append(',');
                }
                first = false;
                newlineIndent(sb, depth + 1);
                encodeIndent(sb, item, depth + 1);
            }
            newlineIndent(sb, depth);
            sb.append(']');
        } else if (v instanceof Object[] arr) {
            if (arr.length == 0) {
                sb.append("[]");
                return;
            }
            sb.append('[');
            for (int i = 0; i < arr.length; i++) {
                if (i > 0) {
                    sb.append(',');
                }
                newlineIndent(sb, depth + 1);
                encodeIndent(sb, arr[i], depth + 1);
            }
            newlineIndent(sb, depth);
            sb.append(']');
        } else {
            sb.append(new String(WireJson.marshal(v), StandardCharsets.UTF_8));
        }
    }

    private static void newlineIndent(StringBuilder sb, int depth) {
        sb.append('\n');
        sb.append("  ".repeat(depth));
    }
}
