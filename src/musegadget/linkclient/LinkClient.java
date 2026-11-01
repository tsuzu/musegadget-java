package musegadget.linkclient;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;

import musegadget.MuseGadgetException;
import musegadget.wirejson.WireJson;

/**
 * Constants and wire helpers for the link client, mirroring the
 * linkclient package in the Go port (musegadget.link_client in the
 * reference Python SDK): one control session with a Muse VM. It opens
 * a WebSocket to /v1/noise with the per-VM bearer, runs the Noise XX
 * handshake, then opens a long-lived POST /link-control stream. Both
 * directions of that stream carry JSON messages, each prefixed with
 * its length as a little-endian u32. Device-originated messages to the
 * Muse (sendChat and friends) go as separate HTTP requests multiplexed
 * on the same Noise session.
 */
public final class LinkClient {
    public static final String NOISE_PATH = "/v1/noise";
    public static final String CONTROL_PATH = "/link-control";
    public static final String CHAT_PATH = "/chat/stream";
    public static final String APP_ID = "musegadget";

    public static final long REQUEST_TIMEOUT_MS = 60_000;
    public static final long HANDSHAKE_TIMEOUT_MS = 20_000;
    public static final long PING_INTERVAL_MS = 20_000;
    public static final int MAX_MESSAGE_SIZE = 128 * 1024;
    public static final int MAX_RESPONSE_BYTES = 1024 * 1024;
    public static final int MAX_INBOUND_MESSAGE = 4 * 1024 * 1024;
    /** Documented VM limit: 256 KiB per device control message, including the u32 length prefix. */
    public static final int MAX_CONTROL_MESSAGE_BYTES = 256 * 1024;
    public static final int REGISTER_ID_BYTES = 36; // str(uuid.uuid4())
    public static final int MAX_CHAT_EVENT_BYTES = 256 * 1024;
    public static final int MAX_STREAM_BUFFER_BYTES = 1024 * 1024;
    public static final int MAX_TTS_BUFFER_BYTES = 8 * 1024 * 1024;
    public static final int STREAM_CHUNK_BYTES = 16 * 1024;
    public static final int MAX_VOICE_BYTES = 2 * 1024 * 1024;
    public static final int MAX_IMAGE_BYTES = 2 * 1024 * 1024;
    public static final int REQUEST_CHUNK_BYTES = 16 * 1024;
    public static final int MAX_INLINE_REQUEST_BYTES = 64 * 1024;
    public static final int MAX_CONCURRENT_INVOKES = 4;

    /** Matches JavaScript's encodeURIComponent, as the firmware does. */
    static final String URI_COMPONENT_SAFE = "-_.!~*'()";

    /** Version sent in the User-Agent and device registration (musegadget.__version__). */
    static final String VERSION = "0.1.0";

    private LinkClient() {
    }

    static void log(String message) {
        System.err.println("musegadget: " + message);
    }

    /**
     * The User-Agent header for the WebSocket upgrade, mirroring
     * museapi.UserAgent in the Go port with the Java runtime in place
     * of the Go one.
     */
    public static String userAgent() {
        String system = System.getProperty("os.name", "");
        String machine = System.getProperty("os.arch", "");
        String details = (system + " " + machine).trim();
        return "musegadget/" + VERSION + " (" + details + ") Java/" + Runtime.version().feature();
    }

    /**
     * Frames a control message: little-endian u32 length prefix plus
     * compact JSON.
     */
    public static byte[] encodeMessage(Object obj) {
        byte[] data = WireJson.marshal(obj);
        byte[] out = new byte[4 + data.length];
        out[0] = (byte) data.length;
        out[1] = (byte) (data.length >> 8);
        out[2] = (byte) (data.length >> 16);
        out[3] = (byte) (data.length >> 24);
        System.arraycopy(data, 0, out, 4, data.length);
        return out;
    }

    /** Checks a voice app identity, fixed for a whole connection. */
    public static String validateAppID(String appID) {
        if ("hatch-web".equals(appID)) {
            return appID;
        }
        if (isASCIIDecimal(appID) && appID.length() <= 19) {
            Long value = parseInt64Decimal(appID);
            if (value != null && value > 0) {
                int i = 0;
                while (i < appID.length() && appID.charAt(i) == '0') {
                    i++;
                }
                return appID.substring(i);
            }
        }
        throw new MuseGadgetException("app ID must be a positive int64 or hatch-web");
    }

    private static boolean isASCIIDecimal(String s) {
        if (s == null || s.isEmpty()) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }

    /** Parses an ASCII decimal int64, returning null on overflow (Go's parseInt64Decimal). */
    private static Long parseInt64Decimal(String s) {
        long v = 0;
        for (int i = 0; i < s.length(); i++) {
            long digit = s.charAt(i) - '0';
            if (v > (Long.MAX_VALUE - digit) / 10) {
                return null;
            }
            v = v * 10 + digit;
        }
        return v;
    }

    /**
     * Quotes like JavaScript's encodeURIComponent with the given extra
     * safe set; letters, digits and "_.-~" are never quoted.
     */
    public static String quoteURIComponent(String s, String safe) {
        StringBuilder b = new StringBuilder();
        for (byte c : s.getBytes(StandardCharsets.UTF_8)) {
            int ch = c & 0xFF;
            if ((ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z') || (ch >= '0' && ch <= '9')
                    || ch == '_' || ch == '.' || ch == '-' || ch == '~'
                    || safe.indexOf(ch) >= 0) {
                b.append((char) ch);
            } else {
                b.append('%');
                b.append(Character.toUpperCase(Character.forDigit((ch >> 4) & 0xF, 16)));
                b.append(Character.toUpperCase(Character.forDigit(ch & 0xF, 16)));
            }
        }
        return b.toString();
    }

    /** Builds the WebSocket URL for a VM. */
    public static String noiseURL(String noiseHost, String vmID, String appID) {
        String url = "wss://" + noiseHost + NOISE_PATH + "?vm_id=" + quoteURIComponent(vmID, URI_COMPONENT_SAFE);
        if (appID != null && !appID.isEmpty()) {
            String validated = validateAppID(appID);
            url += "&app_id=" + quoteURIComponent(validated, "");
        }
        return url;
    }

    /** Validates a picture for sendImage. */
    public static void checkImage(byte[] imageBytes, String mimeType) {
        switch (mimeType == null ? "" : mimeType) {
            case "image/jpeg", "image/png", "image/gif", "image/webp" -> {
            }
            default -> throw new MuseGadgetException("images must be JPEG, PNG, GIF or WebP");
        }
        if (imageBytes == null || imageBytes.length == 0) {
            throw new MuseGadgetException("the image is empty");
        }
        if (imageBytes.length > MAX_IMAGE_BYTES) {
            throw new MuseGadgetException("the image is " + commaInt(imageBytes.length)
                    + " bytes; images must be 2 MiB or less");
        }
    }

    static String commaInt(int n) {
        String s = Integer.toString(n);
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            if (i > 0 && (s.length() - i) % 3 == 0) {
                out.append(',');
            }
            out.append(s.charAt(i));
        }
        return out.toString();
    }

    /** A random RFC 4122 version 4 UUID string. */
    public static String newUUID() {
        return UUID.randomUUID().toString();
    }

    /**
     * Returns Muse's acknowledgement in a sendChat, sendVoice or
     * sendImage result, raising {@link RequestRejected} when Muse
     * refused the request and a plain error when it accepted without an
     * acknowledgement.
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> acknowledgement(Map<String, Object> result) {
        Object ok = result.get("ok");
        if (!Boolean.TRUE.equals(ok)) {
            Integer status = null;
            if (result.containsKey("status")) {
                Long value = WireJson.asInt64(result.get("status"));
                if (value != null) {
                    status = value.intValue();
                }
            }
            throw new RequestRejected(status);
        }
        Object response = result.get("response");
        if (!(response instanceof Map)) {
            throw new MuseGadgetException("Muse did not acknowledge the request");
        }
        return (Map<String, Object>) response;
    }
}
