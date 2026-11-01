package musegadget.tests;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;

import musegadget.MuseGadgetException;
import musegadget.noise.ApplicationResponse;
import musegadget.noise.BodyChunk;
import musegadget.noise.DecryptedFrame;
import musegadget.noise.Transport;
import musegadget.streaming.HTTPStatusError;
import musegadget.streaming.NDJSONReader;
import musegadget.streaming.Streaming;
import musegadget.streaming.StreamingRequest;
import musegadget.streaming.StreamingSession;
import musegadget.wirejson.JNum;

/**
 * Port of the Go streaming tests.
 *
 * <p>The Go tests verify the encrypted wire frames with a real Noise
 * transport pair. Here the fake session runs the send-lock check but
 * deliberately does not invoke the encrypt callable (its transport is
 * null): the ceremony, the call counts and the stream state machine are
 * verified at the session boundary, and wire-level verification belongs
 * to the noise package's own tests once it lands.
 */
public final class StreamingTest {
    private StreamingTest() {
    }

    static final class FakeSession implements StreamingSession {
        int sendCalls;
        final List<Long> unregistered = new ArrayList<>();

        @Override
        public Transport transport() {
            return null;
        }

        @Override
        public void sendEncrypted(Callable<List<byte[]>> encrypt, Check check) {
            if (check != null) {
                check.run();
            }
            sendCalls++;
        }

        @Override
        public void unregisterRequest(long streamId) {
            unregistered.add(streamId);
        }
    }

    private static DecryptedFrame responseFrame(int status, String body, boolean end) {
        DecryptedFrame frame = new DecryptedFrame();
        frame.kind = "response";
        frame.streamId = 7;
        ApplicationResponse response = new ApplicationResponse();
        response.status = status;
        response.body = body.getBytes(StandardCharsets.UTF_8);
        response.endBody = end;
        frame.response = response;
        return frame;
    }

    private static DecryptedFrame chunkFrame(String data, boolean end) {
        DecryptedFrame frame = new DecryptedFrame();
        frame.kind = "body_chunk";
        frame.streamId = 7;
        BodyChunk chunk = new BodyChunk();
        chunk.data = data.getBytes(StandardCharsets.UTF_8);
        chunk.endBody = end;
        frame.bodyChunk = chunk;
        return frame;
    }

    public static void runAll() {
        responseFlow();
        statusErrorDrainsBody();
        bufferFull();
        bodyBeforeHead();
        sendAndClose();
        closeAfterEndSendsNoReset();
        ndjsonReader();
        ndjsonReaderErrors();
    }

    private static void responseFlow() {
        FakeSession session = new FakeSession();
        StreamingRequest req = new StreamingRequest(session, 7, Streaming.MAX_BUFFER_BYTES, Streaming.MAX_BUFFER_CHUNKS);
        req.onFrame(responseFrame(200, "he", false));
        req.onFrame(chunkFrame("llo", true));
        Check.eq(200, req.waitResponse(), "WaitResponse status");
        StringBuilder got = new StringBuilder();
        byte[] chunk;
        while ((chunk = req.read()) != null) {
            got.append(new String(chunk, StandardCharsets.UTF_8));
        }
        Check.eq("hello", got.toString(), "body");
        Check.isTrue(req.ended(), "ended");
    }

    private static void statusErrorDrainsBody() {
        StreamingRequest req = new StreamingRequest(new FakeSession(), 7,
                Streaming.MAX_BUFFER_BYTES, Streaming.MAX_BUFFER_CHUNKS);
        req.onFrame(responseFrame(500, "oo", false));
        req.onFrame(chunkFrame("ps", true));
        HTTPStatusError httpErr = null;
        try {
            req.waitResponse();
        } catch (HTTPStatusError e) {
            httpErr = e;
        }
        Check.notNull(httpErr, "HTTPStatusError thrown");
        Check.eq(500, httpErr.status, "status");
        Check.eq("oops", new String(httpErr.body, StandardCharsets.UTF_8), "drained body");
        Check.eq("request refused: HTTP 500", httpErr.getMessage(), "message");
    }

    private static void bufferFull() {
        StreamingRequest req = new StreamingRequest(new FakeSession(), 7, 4, Streaming.MAX_BUFFER_CHUNKS);
        req.onFrame(responseFrame(200, "12345", false));
        try {
            req.read();
            throw new AssertionError("buffer full: expected an error");
        } catch (MuseGadgetException e) {
            Check.isTrue(e.getMessage().contains("buffer full"), "buffer full message: " + e.getMessage());
        }
    }

    private static void bodyBeforeHead() {
        StreamingRequest req = new StreamingRequest(new FakeSession(), 7,
                Streaming.MAX_BUFFER_BYTES, Streaming.MAX_BUFFER_CHUNKS);
        req.onFrame(chunkFrame("x", false));
        try {
            req.read();
            throw new AssertionError("body before head: expected an error");
        } catch (MuseGadgetException e) {
            Check.isTrue(e.getMessage().contains("before head"), "before head message: " + e.getMessage());
        }
    }

    private static void sendAndClose() {
        FakeSession session = new FakeSession();
        StreamingRequest req = new StreamingRequest(session, 7,
                Streaming.MAX_BUFFER_BYTES, Streaming.MAX_BUFFER_CHUNKS);

        req.sendBody("abc".getBytes(StandardCharsets.UTF_8), false, null);
        Check.eq(1, session.sendCalls, "one send for the body chunk");
        try {
            req.sendBody(new byte[Streaming.MAX_SEND_BYTES + 1], false, null);
            throw new AssertionError("oversize chunk accepted");
        } catch (MuseGadgetException e) {
            Check.isTrue(e.getMessage().contains("64 KiB"), "oversize message");
        }
        Check.eq(1, session.sendCalls, "oversize chunk consumed no send");

        req.halfClose();
        Check.eq(2, session.sendCalls, "half-close sends the EOF chunk");
        try {
            req.sendBody("x".getBytes(StandardCharsets.UTF_8), false, null);
            throw new AssertionError("send after half-close accepted");
        } catch (MuseGadgetException e) {
            Check.isTrue(e.getMessage().contains("already closed"), "send after close message");
        }

        // Not ended on the response side: close must reset the stream.
        req.close();
        Check.eq(3, session.sendCalls, "close sends a reset");
        Check.eq(List.of(7L), session.unregistered, "unregistered");

        // A second close is a no-op.
        req.close();
        Check.eq(3, session.sendCalls, "second close sends nothing");
    }

    private static void closeAfterEndSendsNoReset() {
        FakeSession session = new FakeSession();
        StreamingRequest req = new StreamingRequest(session, 7,
                Streaming.MAX_BUFFER_BYTES, Streaming.MAX_BUFFER_CHUNKS);
        req.sendBody("done".getBytes(StandardCharsets.UTF_8), true, null);
        Check.eq(1, session.sendCalls, "final body chunk sent");
        req.onFrame(responseFrame(200, "", true));
        req.close();
        Check.eq(1, session.sendCalls, "close after end sends no reset");
        Check.eq(List.of(7L), session.unregistered, "unregistered");
    }

    private static NDJSONReader.ChunkSource chunkSource(byte[]... chunks) {
        List<byte[]> queue = new ArrayList<>(List.of(chunks));
        return () -> queue.isEmpty() ? null : queue.remove(0);
    }

    private static void ndjsonReader() {
        NDJSONReader reader = new NDJSONReader(chunkSource(
                "{\"a\":1}\n{\"b\":".getBytes(StandardCharsets.UTF_8),
                "2}\r\n\n{\"c\":3}\n".getBytes(StandardCharsets.UTF_8)), 0);
        List<String> keys = new ArrayList<>();
        Map<String, Object> record;
        while ((record = reader.next()) != null) {
            keys.addAll(record.keySet());
        }
        Check.eq("a,b,c", String.join(",", keys), "record keys");

        NDJSONReader values = new NDJSONReader(chunkSource(
                "{\"a\":1}\n".getBytes(StandardCharsets.UTF_8)), 0);
        Map<String, Object> first = values.next();
        Check.eq(new JNum("1"), first.get("a"), "number shape kept");
    }

    private static void ndjsonReaderErrors() {
        record Case(String name, byte[][] chunks, int maxLine, String want) {
        }
        List<Case> cases = List.of(
                new Case("truncated", new byte[][]{"{\"a\":1}".getBytes(StandardCharsets.UTF_8)}, 0,
                        "response ended within an NDJSON record"),
                new Case("invalid", new byte[][]{"{nope}\n".getBytes(StandardCharsets.UTF_8)}, 0,
                        "invalid NDJSON record"),
                new Case("non-object", new byte[][]{"[1,2]\n".getBytes(StandardCharsets.UTF_8)}, 0,
                        "NDJSON record must be an object"),
                new Case("too large", new byte[][]{"{\"aaaaaaaaaa\":1}\n".getBytes(StandardCharsets.UTF_8)}, 8,
                        "NDJSON line too large"));
        for (Case c : cases) {
            NDJSONReader reader = new NDJSONReader(chunkSource(c.chunks()), c.maxLine());
            try {
                while (reader.next() != null) {
                    // drain
                }
                throw new AssertionError(c.name() + ": expected an error");
            } catch (MuseGadgetException e) {
                Check.isTrue(e.getMessage().contains(c.want()),
                        c.name() + ": error = " + e.getMessage() + ", want " + c.want());
            }
        }
        try {
            new NDJSONReader(chunkSource(), -1);
            throw new AssertionError("negative line limit accepted");
        } catch (MuseGadgetException e) {
            Check.isTrue(e.getMessage().contains("line limit"), "line limit message");
        }
    }
}
