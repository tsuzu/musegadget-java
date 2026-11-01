package musegadget.service;

import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

import musegadget.MuseGadgetException;
import musegadget.wirejson.Obj;
import musegadget.wirejson.WireJson;

/**
 * The local message socket; port of Go service/socket.go on
 * {@link UnixDomainSocketAddress}. The service binds the socket and
 * forwards one-line JSON requests to the registered session;
 * {@code musegadget send-user-msg} is the client.
 *
 * <p>DIFFERENCE from Go: Go sets 10s read/write deadlines on each
 * connection (and a 90s deadline on the client). Java's unix-domain
 * SocketChannel has no per-operation timeout option, so connections are
 * served on daemon threads in blocking mode without deadlines; a stuck
 * client can hold its own handler thread but nothing else.
 */
public final class LocalSocket {
    private LocalSocket() {
    }

    /** Bounds one local-socket request line (4 MiB). */
    public static final int MAX_LOCAL_REQUEST = 4 << 20;
    static final int MAX_IMAGE_BYTES = 2 * 1024 * 1024;

    /** Answers one local-socket request object. */
    @FunctionalInterface
    public interface LocalHandler {
        Map<String, Object> handle(Map<String, Object> request);
    }

    /**
     * Binds the unix socket: parent dir 0755, file 0660, as in the
     * reference. (Go also chowns root:account-group when privileged;
     * Java cannot chown to an arbitrary gid portably, so the group is
     * accepted but not applied — the 0660 mode still applies.)
     */
    public static ServerSocketChannel serveLocalSocket(String path, int gid) throws IOException {
        Path socketPath = Path.of(path);
        Path parent = socketPath.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
            try {
                Files.setPosixFilePermissions(parent, PosixFilePermissions.fromString("rwxr-xr-x"));
            } catch (RuntimeException ignored) {
            }
        }
        Files.deleteIfExists(socketPath);
        ServerSocketChannel listener = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
        listener.bind(UnixDomainSocketAddress.of(socketPath));
        try {
            Files.setPosixFilePermissions(socketPath, PosixFilePermissions.fromString("rw-rw----"));
        } catch (RuntimeException ignored) {
        }
        return listener;
    }

    /** Serves connections until the listener is closed. */
    public static void acceptLocal(ServerSocketChannel listener, LocalHandler handler) {
        while (true) {
            SocketChannel conn;
            try {
                conn = listener.accept();
            } catch (IOException | RuntimeException e) {
                return;
            }
            Thread thread = new Thread(() -> serveLocalConn(conn, handler));
            thread.setDaemon(true);
            thread.start();
        }
    }

    private static void serveLocalConn(SocketChannel conn, LocalHandler handler) {
        try (conn) {
            LineRead read = readBoundedLine(conn, MAX_LOCAL_REQUEST);
            if (read == null) {
                return;
            }
            Map<String, Object> reply;
            if (read.overLimit()) {
                reply = errorReply("the request is over 4 MiB");
                // Drain the rest of the line, unless the bounded read
                // already consumed its terminating newline.
                byte[] line = read.line();
                if (line.length == 0 || line[line.length - 1] != '\n') {
                    drainLine(conn);
                }
            } else {
                reply = handleLocalLine(read.line(), handler);
            }
            byte[] out = WireJson.marshal(reply);
            ByteBuffer buffer = ByteBuffer.allocate(out.length + 1);
            buffer.put(out);
            buffer.put((byte) '\n');
            buffer.flip();
            while (buffer.hasRemaining()) {
                conn.write(buffer);
            }
        } catch (IOException | RuntimeException ignored) {
            // The reference likewise drops a failed connection quietly.
        }
    }

    private record LineRead(byte[] line, boolean overLimit) {
    }

    private static LineRead readBoundedLine(SocketChannel conn, int limit) throws IOException {
        java.io.ByteArrayOutputStream line = new java.io.ByteArrayOutputStream();
        ByteBuffer chunk = ByteBuffer.allocate(8192);
        while (true) {
            chunk.clear();
            int n = conn.read(chunk);
            if (n < 0) {
                if (line.size() == 0) {
                    return null;
                }
                return new LineRead(line.toByteArray(), false);
            }
            chunk.flip();
            while (chunk.hasRemaining()) {
                byte b = chunk.get();
                line.write(b);
                if (line.size() > limit) {
                    return new LineRead(line.toByteArray(), true);
                }
                if (b == '\n') {
                    return new LineRead(line.toByteArray(), false);
                }
            }
        }
    }

    private static void drainLine(SocketChannel conn) throws IOException {
        ByteBuffer chunk = ByteBuffer.allocate(8192);
        while (true) {
            chunk.clear();
            int n = conn.read(chunk);
            if (n < 0) {
                return;
            }
            chunk.flip();
            while (chunk.hasRemaining()) {
                if (chunk.get() == '\n') {
                    return;
                }
            }
        }
    }

    static Map<String, Object> handleLocalLine(byte[] line, LocalHandler handler) {
        Map<String, Object> request;
        try {
            request = WireJson.decodeMap(line);
        } catch (RuntimeException e) {
            return errorReply("expected {\"message\": \"...\"}");
        }
        return handler.handle(request);
    }

    static Map<String, Object> errorReply(String message) {
        Map<String, Object> reply = new LinkedHashMap<>();
        reply.put("ok", false);
        reply.put("error", message);
        return reply;
    }

    /** Validates a picture for sendImage, mirroring linkclient.CheckImage. */
    static String checkImage(byte[] imageBytes, String mimeType) {
        switch (mimeType) {
            case "image/jpeg", "image/png", "image/gif", "image/webp":
                break;
            default:
                return "images must be JPEG, PNG, GIF or WebP";
        }
        if (imageBytes.length == 0) {
            return "the image is empty";
        }
        if (imageBytes.length > MAX_IMAGE_BYTES) {
            return "the image is " + commas(imageBytes.length) + " bytes; images must be 2 MiB or less";
        }
        return null;
    }

    static String commas(long n) {
        String text = Long.toString(n);
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            if (i > 0 && (text.length() - i) % 3 == 0) {
                out.append(',');
            }
            out.append(text.charAt(i));
        }
        return out.toString();
    }

    /**
     * Delivers one message through a running service's local socket
     * (what {@code musegadget send-user-msg} uses). Throws
     * MuseGadgetException with the service's error, or with
     * "no response from the running musegadget service" when there is
     * no usable reply.
     */
    public static void sendLocalMessage(String socketPath, String message, String sessionID,
                                        LocalImage image) {
        Obj request = new Obj().set("message", message);
        if (sessionID != null && !sessionID.isEmpty()) {
            request.set("session_id", sessionID);
        }
        if (image != null) {
            request.set("image", new Obj()
                    .set("mime_type", image.mimeType)
                    .set("data_base64", Base64.getEncoder().encodeToString(image.data))
                    .set("filename", image.filename));
        }
        Map<String, Object> reply;
        try (SocketChannel conn = SocketChannel.open(StandardProtocolFamily.UNIX)) {
            conn.connect(UnixDomainSocketAddress.of(socketPath));
            byte[] out = WireJson.marshal(request);
            ByteBuffer buffer = ByteBuffer.allocate(out.length + 1);
            buffer.put(out);
            buffer.put((byte) '\n');
            buffer.flip();
            while (buffer.hasRemaining()) {
                conn.write(buffer);
            }
            byte[] line = readOneLine(conn);
            if (line == null || line.length == 0) {
                throw new MuseGadgetException("no response from the running musegadget service");
            }
            try {
                reply = WireJson.decodeMap(line);
            } catch (RuntimeException e) {
                throw new MuseGadgetException("no response from the running musegadget service");
            }
        } catch (IOException e) {
            throw new MuseGadgetException(
                    "no response from the running musegadget service: " + e.getMessage(), e);
        }
        if (Boolean.TRUE.equals(reply.get("ok"))) {
            return;
        }
        String error = WireJson.asString(reply.get("error"));
        if (error != null && !error.isEmpty()) {
            throw new MuseGadgetException(error);
        }
        throw new MuseGadgetException("the running musegadget service reported an error");
    }

    private static byte[] readOneLine(SocketChannel conn) throws IOException {
        java.io.ByteArrayOutputStream line = new java.io.ByteArrayOutputStream();
        ByteBuffer chunk = ByteBuffer.allocate(8192);
        while (true) {
            chunk.clear();
            int n = conn.read(chunk);
            if (n < 0) {
                return line.size() == 0 ? null : line.toByteArray();
            }
            chunk.flip();
            while (chunk.hasRemaining()) {
                byte b = chunk.get();
                line.write(b);
                if (b == '\n') {
                    return line.toByteArray();
                }
            }
        }
    }

    static String decodeUtf8(byte[] bytes) {
        return new String(bytes, StandardCharsets.UTF_8);
    }
}
