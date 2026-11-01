package musegadget.ble;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import musegadget.MuseGadgetException;

/**
 * Chunked framing for messages larger than one BLE packet; mirrors
 * {@code musegadget.ble_framing} (Go: ble/framing.go).
 *
 * <p>Both directions use the same frame: {@code 0xFE}, chunk index, total
 * chunks, then a payload fragment. A write or notification that does not
 * start with {@code 0xFE} (or is shorter than a header) is a complete,
 * unchunked message.
 */
public final class Framing {
    private Framing() {
    }

    public static final int CHUNK_MAGIC = 0xFE;
    public static final int HEADER_BYTES = 3;
    public static final int MAX_PACKET_BYTES = 160;
    public static final int MAX_CHUNKS = 255;
    public static final int MAX_MESSAGE_BYTES = 8192;
    public static final int DEFAULT_ATT_MTU = 23;

    /**
     * Splits {@code data} into framed packets that fit one notification at
     * {@code mtu}. Every packet is 0xFE, chunk index, total chunks, then a
     * fragment.
     *
     * @throws MuseGadgetException when the MTU leaves no room for a chunk,
     *         or the message would need more than {@link #MAX_CHUNKS} chunks
     *         (mirrors the Go error returns).
     */
    public static List<byte[]> encodeChunks(byte[] data, int mtu) {
        int notifyMax;
        if (mtu > 3) {
            notifyMax = Math.min(MAX_PACKET_BYTES, mtu - 3);
        } else {
            notifyMax = 20;
        }
        int usable = notifyMax - HEADER_BYTES;
        if (usable < 1) {
            throw new MuseGadgetException("ble: MTU " + mtu + " leaves no room for a chunk");
        }
        int total = data.length == 0 ? 1 : (data.length + usable - 1) / usable;
        if (total > MAX_CHUNKS) {
            throw new MuseGadgetException(
                    "ble: message needs " + total + " chunks (max " + MAX_CHUNKS + ")");
        }
        List<byte[]> packets = new ArrayList<>(total);
        for (int i = 0; i < total; i++) {
            int start = i * usable;
            int end = Math.min(start + usable, data.length);
            byte[] packet = new byte[HEADER_BYTES + (end - start)];
            packet[0] = (byte) CHUNK_MAGIC;
            packet[1] = (byte) i;
            packet[2] = (byte) total;
            System.arraycopy(data, start, packet, HEADER_BYTES, end - start);
            packets.add(packet);
        }
        return packets;
    }

    /**
     * Reassembles chunked writes, strictly in order. Index 0, or a change
     * in the total, starts a new message. An out-of-order chunk or an
     * oversize message discards what has been collected. A packet that does
     * not start with 0xFE (or is shorter than a header) is a complete,
     * unchunked message.
     *
     * <p>{@link #feed} returns the completed message, or {@code null} while
     * a message is still incomplete (the Python {@code bytes | None}
     * semantics; Go returns {@code (message, complete)}).
     */
    public static final class ChunkAssembler {
        private final int maxBytes;
        private final ByteArrayOutputStream buf = new ByteArrayOutputStream();
        private int total;
        private int next;

        /** Creates an assembler with the default message cap. */
        public ChunkAssembler() {
            this(MAX_MESSAGE_BYTES);
        }

        public ChunkAssembler(int maxBytes) {
            this.maxBytes = maxBytes;
        }

        /** Discards any partial message. */
        public void reset() {
            buf.reset();
            total = 0;
            next = 0;
        }

        /**
         * Adds one write; returns the complete message once one is
         * available, otherwise {@code null}.
         */
        public byte[] feed(byte[] packet) {
            if (packet.length < HEADER_BYTES || (packet[0] & 0xFF) != CHUNK_MAGIC) {
                return Arrays.copyOf(packet, packet.length);
            }
            int index = packet[1] & 0xFF;
            int totalChunks = packet[2] & 0xFF;
            if (totalChunks == 0) {
                reset();
                return null;
            }
            if (index == 0 || totalChunks != total) {
                buf.reset();
                next = 0;
                total = totalChunks;
            }
            if (index != next || index >= total) {
                reset();
                return null;
            }
            if (buf.size() + (packet.length - HEADER_BYTES) > maxBytes) {
                reset();
                return null;
            }
            buf.write(packet, HEADER_BYTES, packet.length - HEADER_BYTES);
            next = index + 1;
            if (next < total) {
                return null;
            }
            byte[] message = buf.toByteArray();
            reset();
            return message;
        }
    }
}
