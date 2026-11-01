package musegadget.streaming;

import java.util.ArrayDeque;
import java.util.Map;

import musegadget.MuseGadgetException;
import musegadget.wirejson.WireJson;

/**
 * Yields JSON objects from arbitrarily fragmented NDJSON. LF is required
 * even on the last record; CRLF and blank lines are accepted. Malformed
 * JSON, non-object records and a truncated final line fail explicitly.
 * Mirrors streaming.NDJSONReader in the Go port.
 */
public final class NDJSONReader {

    /**
     * Returns the next chunk of a stream, or {@code null} at its end
     * (Go's io.EOF). Errors are thrown as MuseGadgetException.
     */
    @FunctionalInterface
    public interface ChunkSource {
        byte[] next();
    }

    private final ChunkSource next;
    private final int maxLine;
    private byte[] pending = new byte[0];
    private final ArrayDeque<Map<String, Object>> records = new ArrayDeque<>();
    private boolean eof;
    private RuntimeException error;

    /** Creates a reader over chunk source next. A maxLineBytes of 0 uses the 1 MiB default. */
    public NDJSONReader(ChunkSource next, int maxLineBytes) {
        if (maxLineBytes == 0) {
            maxLineBytes = Streaming.MAX_LINE_BYTES;
        }
        if (maxLineBytes < 1) {
            throw new MuseGadgetException("line limit must be positive");
        }
        this.next = next;
        this.maxLine = maxLineBytes;
    }

    /** Returns the next record, or {@code null} when the stream is exhausted (Go's io.EOF). */
    public Map<String, Object> next() {
        while (records.isEmpty()) {
            if (error != null) {
                throw error;
            }
            if (eof) {
                return null;
            }
            try {
                fill();
            } catch (RuntimeException e) {
                error = e;
                throw e;
            }
        }
        return records.pollFirst();
    }

    private void fill() {
        byte[] chunk = next.next();
        if (chunk == null) {
            eof = true;
            if (pending.length > 0) {
                throw new MuseGadgetException("response ended within an NDJSON record");
            }
            return;
        }
        int offset = 0;
        while (offset < chunk.length) {
            int newline = indexByte(chunk, offset, (byte) '\n');
            int segmentEnd = newline < 0 ? chunk.length : newline + 1;
            int segmentLen = segmentEnd - offset;
            if (pending.length + segmentLen > maxLine) {
                throw new MuseGadgetException("NDJSON line too large");
            }
            byte[] merged = new byte[pending.length + segmentLen];
            System.arraycopy(pending, 0, merged, 0, pending.length);
            System.arraycopy(chunk, offset, merged, pending.length, segmentLen);
            pending = merged;
            offset = segmentEnd;
            if (newline >= 0) {
                emitLine();
            }
        }
    }

    private void emitLine() {
        byte[] line = pending;
        pending = new byte[0];
        if (trimSpace(line).length == 0) {
            return;
        }
        Object value;
        try {
            value = WireJson.decode(line);
        } catch (RuntimeException e) {
            throw new MuseGadgetException("invalid NDJSON record");
        }
        Map<String, Object> record = WireJson.asMap(value);
        if (record == null) {
            throw new MuseGadgetException("NDJSON record must be an object");
        }
        records.addLast(record);
    }

    private static int indexByte(byte[] b, int from, byte c) {
        for (int i = from; i < b.length; i++) {
            if (b[i] == c) {
                return i;
            }
        }
        return -1;
    }

    private static byte[] trimSpace(byte[] b) {
        int start = 0;
        int end = b.length;
        while (start < end && isSpace(b[start])) {
            start++;
        }
        while (end > start && isSpace(b[end - 1])) {
            end--;
        }
        byte[] out = new byte[end - start];
        System.arraycopy(b, start, out, 0, out.length);
        return out;
    }

    private static boolean isSpace(byte c) {
        return c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == 0x0B || c == 0x0C;
    }
}
