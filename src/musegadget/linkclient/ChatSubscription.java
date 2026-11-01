package musegadget.linkclient;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Map;

import musegadget.MuseGadgetException;
import musegadget.wirejson.WireJson;

/**
 * An active /chat/subscribe NDJSON stream. Only events (JSON objects
 * with type == "event") are delivered. Mirrors
 * linkclient.ChatSubscription in the Go port.
 */
public final class ChatSubscription {
    private final HttpStream stream;
    private final Session session;
    private byte[] pending = new byte[0];
    private final ArrayDeque<Map<String, Object>> queue = new ArrayDeque<>();
    private boolean eof;

    ChatSubscription(HttpStream stream, Session session) {
        this.stream = stream;
        this.session = session;
    }

    /** Returns the next chat event, or {@code null} at the end of the stream (Go's io.EOF). */
    public Map<String, Object> next() {
        return next(0);
    }

    /** Like {@link #next()} but gives up after timeoutMs (0 = wait indefinitely). */
    public Map<String, Object> next(long timeoutMs) {
        while (queue.isEmpty()) {
            if (eof) {
                return null;
            }
            byte[] chunk = stream.next(timeoutMs);
            if (chunk == null) {
                eof = true;
                if (pending.length > 0) {
                    Map<String, Object> event = chatEvent(pending);
                    if (event != null) {
                        queue.addLast(event);
                    }
                    pending = new byte[0];
                }
                continue;
            }
            byte[] merged = new byte[pending.length + chunk.length];
            System.arraycopy(pending, 0, merged, 0, pending.length);
            System.arraycopy(chunk, 0, merged, pending.length, chunk.length);
            pending = merged;
            if (pending.length > LinkClient.MAX_CHAT_EVENT_BYTES) {
                throw new MuseGadgetException("Muse chat event exceeds 256 KiB");
            }
            while (true) {
                int idx = indexByte(pending, (byte) '\n');
                if (idx < 0) {
                    break;
                }
                byte[] line = new byte[idx + 1];
                System.arraycopy(pending, 0, line, 0, idx + 1);
                byte[] rest = new byte[pending.length - idx - 1];
                System.arraycopy(pending, idx + 1, rest, 0, rest.length);
                pending = rest;
                Map<String, Object> event = chatEvent(line);
                if (event != null) {
                    queue.addLast(event);
                }
                if (pending.length > LinkClient.MAX_CHAT_EVENT_BYTES) {
                    throw new MuseGadgetException("Muse chat event exceeds 256 KiB");
                }
            }
        }
        return queue.pollFirst();
    }

    /** Ends the subscription. */
    public void close() {
        session.setChatSubscribed(false);
        stream.close();
    }

    private static Map<String, Object> chatEvent(byte[] raw) {
        if (new String(raw, StandardCharsets.UTF_8).trim().isEmpty()) {
            return null;
        }
        Object value;
        try {
            value = WireJson.decode(raw);
        } catch (RuntimeException e) {
            LinkClient.log("dropping malformed chat event (" + raw.length + " bytes)");
            return null;
        }
        Map<String, Object> event = WireJson.asMap(value);
        if (event == null || !"event".equals(event.get("type"))) {
            return null;
        }
        return event;
    }

    private static int indexByte(byte[] b, byte c) {
        for (int i = 0; i < b.length; i++) {
            if (b[i] == c) {
                return i;
            }
        }
        return -1;
    }
}
