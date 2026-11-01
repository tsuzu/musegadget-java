package musegadget.executor;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;

import musegadget.wirejson.Obj;
import musegadget.wirejson.WireJson;

/**
 * Chunked file transfer with a {@code .musegadget-partial} staging file;
 * port of musegadget.fileops / Go executor/fileops.go. Each operation
 * returns an {@link OpResult}: a payload Obj on success, or the error
 * string the reference would put in the result's "error" field.
 *
 * <p>Like the Go port (and unlike the Python reference, which uses a
 * child process), these run in-process.
 */
public final class FileOps {
    private FileOps() {
    }

    public static final int FILE_CHUNK_BYTES = 64 * 1024;
    private static final int MAX_READ_BYTES = 64 * 1024;

    /** payload is set when error is null, and vice versa. */
    public record OpResult(Obj payload, String error) {
        static OpResult ok(Obj payload) {
            return new OpResult(payload, null);
        }

        static OpResult fail(String error) {
            return new OpResult(null, error);
        }

        public boolean isOk() {
            return error == null;
        }
    }

    private static Object[] paramIntOr(Map<String, Object> request, String key, long defaultValue) {
        // Returns {Long value, String error}.
        if (!request.containsKey(key) || !WireJson.truthy(request.get(key))) {
            return new Object[]{defaultValue, null};
        }
        Object value = request.get(key);
        Long n = Executor.looseInt(value);
        if (n != null) {
            return new Object[]{n, null};
        }
        return new Object[]{null, "invalid " + key + " value: " + Executor.goValue(value)};
    }

    private static String requireAbsolutePath(Map<String, Object> request) {
        String path = WireJson.asString(request.get("path"));
        if (path == null || path.isEmpty() || !Path.of(path).isAbsolute()) {
            return null;
        }
        return path;
    }

    static String partialPath(String target) {
        Path t = Path.of(target);
        Path dir = t.getParent();
        String name = t.getFileName().toString();
        String partial = "." + name + ".musegadget-partial";
        return dir == null ? partial : dir.resolve(partial).toString();
    }

    static String openError(String path, IOException e) {
        if (e instanceof NoSuchFileException) {
            return "open " + path + ": no such file or directory";
        }
        if (e instanceof AccessDeniedException) {
            return "open " + path + ": permission denied";
        }
        if (e instanceof FileAlreadyExistsException) {
            return "open " + path + ": file exists";
        }
        String msg = e.getMessage();
        return msg != null ? msg : e.toString();
    }

    /** Implements the file.read operation. */
    public static OpResult fileRead(Map<String, Object> request) {
        String path = requireAbsolutePath(request);
        if (path == null) {
            return OpResult.fail("path must be an absolute path");
        }
        Object[] off = paramIntOr(request, "offset", 0);
        if (off[1] != null) {
            return OpResult.fail((String) off[1]);
        }
        long offset = (Long) off[0];
        Object[] lim = paramIntOr(request, "limit", MAX_READ_BYTES);
        if (lim[1] != null) {
            return OpResult.fail((String) lim[1]);
        }
        long limit = (Long) lim[0];
        if (limit > MAX_READ_BYTES) {
            limit = MAX_READ_BYTES;
        }
        if (offset < 0 || limit <= 0) {
            return OpResult.fail("offset must be >= 0 and limit > 0");
        }
        Path p = Path.of(path);
        long size;
        byte[] data;
        try (FileChannel channel = FileChannel.open(p, StandardOpenOption.READ)) {
            size = channel.size();
            // Read one byte past the limit so eof is unambiguous (procfs
            // reports size 0 for files that do have content).
            ByteBuffer buffer = ByteBuffer.allocate((int) limit + 1);
            channel.position(offset);
            while (buffer.hasRemaining()) {
                if (channel.read(buffer) < 0) {
                    break;
                }
            }
            data = new byte[buffer.position()];
            buffer.flip();
            buffer.get(data);
        } catch (IOException e) {
            return OpResult.fail(openError(path, e));
        }
        boolean eof = data.length <= limit;
        byte[] out = eof ? data : java.util.Arrays.copyOf(data, (int) limit);
        return OpResult.ok(new Obj()
                .set("path", path)
                .set("size", size)
                .set("offset", offset)
                .set("next_offset", offset + out.length)
                .set("eof", eof)
                .set("data_b64", Base64.getEncoder().encodeToString(out)));
    }

    /** Implements the file.write operation. */
    public static OpResult fileWrite(Map<String, Object> request) {
        String path = requireAbsolutePath(request);
        if (path == null) {
            return OpResult.fail("path must be an absolute path");
        }
        Object[] off = paramIntOr(request, "offset", 0);
        if (off[1] != null) {
            return OpResult.fail((String) off[1]);
        }
        long offset = (Long) off[0];
        String rawB64 = WireJson.asString(request.get("data_b64"));
        byte[] data;
        try {
            data = Base64.getDecoder().decode(rawB64 == null ? "" : rawB64);
        } catch (IllegalArgumentException e) {
            return OpResult.fail("illegal base64 data at input byte " + base64ErrorIndex(rawB64));
        }
        if (data.length > FILE_CHUNK_BYTES) {
            return OpResult.fail("chunk larger than " + FILE_CHUNK_BYTES + " bytes");
        }
        String partial = partialPath(path);
        Path partialP = Path.of(partial);
        FileChannel file;
        try {
            if (offset == 0) {
                if (WireJson.truthy(request.get("create_parents"))) {
                    Path parent = Path.of(path).getParent();
                    if (parent != null) {
                        Files.createDirectories(parent);
                    }
                }
                file = FileChannel.open(partialP, StandardOpenOption.WRITE,
                        StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
                // The staged file may be resumed by a later chunk, so it
                // must never be group- or world-readable whatever the umask.
                try {
                    Files.setPosixFilePermissions(partialP,
                            PosixFilePermissions.fromString("rw-------"));
                } catch (UnsupportedOperationException | IOException ignored) {
                    // Non-POSIX filesystem: permissions do not apply.
                }
            } else {
                if (!Files.exists(partialP)) {
                    return OpResult.fail("no write in progress; start at offset 0");
                }
                file = FileChannel.open(partialP, StandardOpenOption.WRITE);
            }
        } catch (IOException e) {
            return OpResult.fail(openError(partial, e));
        }
        long written;
        try {
            long[] result = appendChunk(file, data, offset);
            if (result == null) {
                // appendChunk already reported through exception path below.
                throw new IOException("append failed");
            }
            written = result[0];
            if (result.length > 1 && result[1] != 0) {
                // unreachable placeholder
            }
        } catch (AppendException e) {
            return OpResult.fail(e.getMessage());
        } catch (IOException e) {
            return OpResult.fail(e.getMessage());
        }
        if (!WireJson.truthy(request.get("final"))) {
            return OpResult.ok(new Obj()
                    .set("path", path)
                    .set("received", written)
                    .set("complete", false));
        }
        String digest;
        try {
            digest = hashFile(partialP);
        } catch (IOException e) {
            return OpResult.fail(openError(partial, e));
        }
        String expected = WireJson.asString(request.get("sha256"));
        if (expected != null && !expected.isEmpty() && !expected.toLowerCase(java.util.Locale.ROOT).equals(digest)) {
            try {
                Files.deleteIfExists(partialP);
            } catch (IOException ignored) {
            }
            return OpResult.fail("sha256 mismatch; write discarded");
        }
        try {
            Set<PosixFilePermission> mode = PosixFilePermissions.fromString("rw-r--r--");
            Path target = Path.of(path);
            if (Files.exists(target)) {
                try {
                    mode = Files.getPosixFilePermissions(target);
                } catch (UnsupportedOperationException ignored) {
                }
            }
            // The reference masks 0644 by the process umask; Java cannot
            // read the umask portably, so 0644 is used as-is (and an
            // existing target's mode wins, as in the reference).
            try {
                Files.setPosixFilePermissions(partialP, mode);
            } catch (UnsupportedOperationException ignored) {
            }
            boolean overwritePresent = request.containsKey("overwrite");
            if (!overwritePresent || WireJson.truthy(request.get("overwrite"))) {
                Files.move(partialP, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } else {
                String err = publishNoOverwrite(partialP, target);
                if (err != null) {
                    return OpResult.fail(err);
                }
            }
        } catch (IOException e) {
            return OpResult.fail(e.getMessage());
        }
        return OpResult.ok(new Obj()
                .set("path", path)
                .set("size", written)
                .set("sha256", digest)
                .set("complete", true));
    }

    private static int base64ErrorIndex(String s) {
        // Best-effort index for the error string; the exact wording of a
        // base64 failure is not part of the wire contract.
        if (s == null) {
            return 0;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z' || c >= '0' && c <= '9'
                    || c == '+' || c == '/' || c == '=';
            if (!ok) {
                return i;
            }
        }
        return s.length();
    }

    private static final class AppendException extends Exception {
        AppendException(String message) {
            super(message);
        }
    }

    /** Appends one chunk; returns {endPosition}. The channel is closed. */
    private static long[] appendChunk(FileChannel file, byte[] data, long offset) throws AppendException {
        try (file) {
            long size = file.size();
            if (offset != size) {
                throw new AppendException("expected offset " + size + ", got " + offset);
            }
            file.position(size);
            ByteBuffer buffer = ByteBuffer.wrap(data);
            while (buffer.hasRemaining()) {
                file.write(buffer);
            }
            return new long[]{file.position()};
        } catch (IOException e) {
            throw new AppendException(e.getMessage());
        }
    }

    static String hashFile(Path path) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
        try (var in = Files.newInputStream(path)) {
            byte[] buffer = new byte[1024 * 1024];
            int n;
            while ((n = in.read(buffer)) >= 0) {
                digest.update(buffer, 0, n);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    /**
     * Installs the staged file without ever replacing an existing
     * destination: hard-link first (the reference's publishNoOverwrite),
     * with the create-exclusive-then-rename fallback when links are not
     * permitted. Returns an error string, or null on success.
     */
    private static String publishNoOverwrite(Path partial, Path path) {
        try {
            Files.createLink(path, partial);
            Files.deleteIfExists(partial);
            return null;
        } catch (FileAlreadyExistsException e) {
            try {
                Files.deleteIfExists(partial);
            } catch (IOException ignored) {
            }
            return "file exists and overwrite is false";
        } catch (IOException | UnsupportedOperationException e) {
            // Fall through to the reservation-based publish for the
            // EPERM/EMLINK/ENOSYS/EOPNOTSUPP cases, as in the reference;
            // other link errors also land here in Java, which cannot see
            // the errno portably.
            String err = publishWithoutLink(partial, path);
            if (err != null) {
                try {
                    Files.deleteIfExists(partial);
                } catch (IOException ignored) {
                }
            }
            return err;
        }
    }

    private static String publishWithoutLink(Path partial, Path path) {
        Set<PosixFilePermission> perms = EnumSet.of(
                PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);
        Object fileKey;
        try {
            Files.createFile(path, PosixFilePermissions.asFileAttribute(perms));
            fileKey = Files.getAttribute(path, "file:fileKey");
        } catch (FileAlreadyExistsException e) {
            return "file exists and overwrite is false";
        } catch (IOException e) {
            return e.getMessage();
        }
        try {
            Files.move(partial, path, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            return null;
        } catch (IOException e) {
            // Drop our reservation only if it is still the file we created.
            try {
                Object current = Files.getAttribute(path, "file:fileKey");
                if (java.util.Objects.equals(current, fileKey)) {
                    Files.deleteIfExists(path);
                }
            } catch (IOException ignored) {
            }
            return e.getMessage();
        }
    }
}
