package musegadget.linkclient;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import musegadget.MuseGadgetException;
import musegadget.wirejson.WireJson;

/**
 * Splits the control stream into length-prefixed JSON messages. A
 * message may span body chunks, so bytes are buffered until complete.
 * Mirrors linkclient.MessageDecoder in the Go port.
 */
public final class MessageDecoder {
    private byte[] buf = new byte[0];

    /**
     * Adds bytes and returns any complete messages. Zero-length frames
     * are keepalives; malformed JSON and non-object messages are
     * dropped.
     */
    public List<Map<String, Object>> feed(byte[] data) {
        if (data != null && data.length > 0) {
            byte[] merged = new byte[buf.length + data.length];
            System.arraycopy(buf, 0, merged, 0, buf.length);
            System.arraycopy(data, 0, merged, buf.length, data.length);
            buf = merged;
        }
        List<Map<String, Object>> messages = new ArrayList<>();
        while (buf.length >= 4) {
            long length = (buf[0] & 0xFFL) | ((buf[1] & 0xFFL) << 8)
                    | ((buf[2] & 0xFFL) << 16) | ((buf[3] & 0xFFL) << 24);
            if (length > LinkClient.MAX_INBOUND_MESSAGE) {
                throw new MuseGadgetException("inbound message too large: " + length);
            }
            if (buf.length < 4 + length) {
                break;
            }
            byte[] raw = new byte[(int) length];
            System.arraycopy(buf, 4, raw, 0, (int) length);
            byte[] rest = new byte[buf.length - 4 - (int) length];
            System.arraycopy(buf, 4 + (int) length, rest, 0, rest.length);
            buf = rest;
            if (raw.length == 0) {
                continue; // keepalive
            }
            Map<String, Object> message;
            try {
                message = WireJson.decodeMap(raw);
            } catch (RuntimeException e) {
                LinkClient.log("dropping malformed control message (" + length + " bytes)");
                continue;
            }
            messages.add(message);
        }
        return messages;
    }
}
