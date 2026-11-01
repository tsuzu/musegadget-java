package musegadget.tests;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import musegadget.MuseGadgetException;
import musegadget.linkclient.ChatSubscription;
import musegadget.linkclient.DeviceDescription;
import musegadget.linkclient.LinkClient;
import musegadget.linkclient.MessageDecoder;
import musegadget.linkclient.Outcome;
import musegadget.linkclient.RunCommandFunc;
import musegadget.linkclient.Session;
import musegadget.linkclient.WsConn;
import musegadget.linkclient.WsConnectException;
import musegadget.linkclient.WsTransport;
import musegadget.noise.ApplicationResponse;
import musegadget.noise.BodyChunk;
import musegadget.noise.CipherState;
import musegadget.noise.Framing;
import musegadget.noise.NoiseFrameDecoder;
import musegadget.noise.Responder;
import musegadget.noise.ServiceFrame;
import musegadget.noise.Transport;
import musegadget.util.Codec;
import musegadget.wirejson.JNum;
import musegadget.wirejson.Obj;
import musegadget.wirejson.WireJson;

/**
 * Port of the Go linkclient tests.
 *
 * <p>The Go tests run the fake VM over a real WebSocket (httptest +
 * gorilla). Java has no WebSocket server in the JDK, so the fake VM
 * here speaks over an in-memory {@link WsConn} pair instead; the Noise
 * responder side is the noise package's own Responder, exactly as in
 * the Go fake VM, so the client is still exercised end to end through
 * the handshake, the service envelope and the control stream.
 */
public final class LinkClientTest {
    private LinkClientTest() {
    }

    public static void runAll() {
        encodeMessageGolden();
        noiseURLAndAppID();
        messageDecoder();
        checkImage();
        upgradeRejectedOutcomes();
        sessionCanOnlyRunOnce();
        sessionEndToEnd();
    }

    // -- Pure wire helpers ----------------------------------------------------

    private static void encodeMessageGolden() {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("a", 1L);
        Obj message = new Obj()
                .set("type", "req")
                .set("id", "x")
                .set("method", "link.register")
                .set("params", params);
        byte[] encoded = LinkClient.encodeMessage(message);
        String want = "410000007b2274797065223a22726571222c226964223a2278222c226d6574686f64223a226c696e6b2e7265676973746572222c22706172616d73223a7b2261223a317d7d";
        Check.eq(want, Codec.hexEncode(encoded), "encode_message golden");
    }

    private static void noiseURLAndAppID() {
        String url = LinkClient.noiseURL("hatch.metaaivm.com", "vm 1/x", "");
        Check.eq("wss://hatch.metaaivm.com/v1/noise?vm_id=vm%201%2Fx", url, "noise url");
        url = LinkClient.noiseURL("h", "v", "00123");
        Check.isTrue(url.endsWith("&app_id=123"), "app_id trimmed: " + url);
        LinkClient.noiseURL("h", "v", "hatch-web");
        for (String bad : List.of("0", "-5", "12345678901234567890", "9223372036854775808", "12a")) {
            try {
                LinkClient.validateAppID(bad);
                throw new AssertionError("app id " + bad + " accepted");
            } catch (MuseGadgetException expected) {
            }
        }
        Check.eq("9223372036854775807", LinkClient.validateAppID("9223372036854775807"), "max int64 app id");
        Check.eq("hatch-web", LinkClient.validateAppID("hatch-web"), "hatch-web app id");
    }

    private static void messageDecoder() {
        MessageDecoder decoder = new MessageDecoder();
        Map<String, Object> single = new LinkedHashMap<>();
        single.put("a", 1L);
        byte[] encoded = LinkClient.encodeMessage(single);
        // Split mid-prefix and mid-body.
        List<Map<String, Object>> messages = decoder.feed(slice(encoded, 0, 3));
        Check.eq(0, messages.size(), "partial feed");
        messages = decoder.feed(slice(encoded, 3, encoded.length));
        Check.eq(1, messages.size(), "rest feed");
        Check.notNull(messages.get(0).get("a"), "decoded key");
        // Keepalive (zero length) skipped; malformed dropped.
        messages = decoder.feed(new byte[]{0, 0, 0, 0});
        Check.eq(0, messages.size(), "keepalive");
        byte[] bad = new byte[4 + 8];
        bad[0] = 8;
        System.arraycopy("not json".getBytes(StandardCharsets.UTF_8), 0, bad, 4, 8);
        messages = decoder.feed(bad);
        Check.eq(0, messages.size(), "malformed dropped");
        // Oversize length is an error.
        try {
            decoder.feed(new byte[]{(byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF});
            throw new AssertionError("oversize message accepted");
        } catch (MuseGadgetException expected) {
        }
    }

    private static void checkImage() {
        LinkClient.checkImage(new byte[]{1}, "image/png");
        try {
            LinkClient.checkImage(new byte[]{1}, "image/bmp");
            throw new AssertionError("bmp accepted");
        } catch (MuseGadgetException expected) {
        }
        try {
            LinkClient.checkImage(null, "image/png");
            throw new AssertionError("empty accepted");
        } catch (MuseGadgetException expected) {
        }
        try {
            LinkClient.checkImage(new byte[LinkClient.MAX_IMAGE_BYTES + 1], "image/png");
            throw new AssertionError("oversize accepted");
        } catch (MuseGadgetException e) {
            Check.isTrue(e.getMessage().contains("2,097,153 bytes"), "oversize error = " + e.getMessage());
        }
    }

    // -- Session outcomes -------------------------------------------------------

    private static final RunCommandFunc RUN_COMMAND_STUB = (name, params, timeoutMs) -> {
        if (name.equals("device.health")) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("version", "0.1.0");
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("ok", true);
            result.put("payload", payload);
            return result;
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", false);
        result.put("error", "unsupported command: " + name);
        return result;
    };

    private static void upgradeRejectedOutcomes() {
        for (Map.Entry<Integer, Outcome> tc : Map.of(
                401, Outcome.AUTH_REJECTED, 403, Outcome.FORBIDDEN).entrySet()) {
            WsTransport refusing = (url, headers) -> {
                throw new WsConnectException(tc.getKey(), "refused");
            };
            Session session = new Session("unused", "x", "bad-token",
                    new DeviceDescription("homelink-000001", "", "", Map.of()), RUN_COMMAND_STUB,
                    new Session.Options().url("ws://in-memory/v1/noise?vm_id=x").wsTransport(refusing));
            Outcome outcome = session.run();
            Check.eq(tc.getValue(), outcome, "HTTP " + tc.getKey() + " outcome");
        }
    }

    private static void sessionCanOnlyRunOnce() {
        WsTransport failing = (url, headers) -> {
            throw new MuseGadgetException("connection refused");
        };
        Session session = new Session("unused", "x", "tok",
                new DeviceDescription("", "", "", Map.of()), RUN_COMMAND_STUB,
                new Session.Options().url("ws://127.0.0.1:1/v1/noise").wsTransport(failing));
        try {
            session.run();
            throw new AssertionError("first run should have failed to connect");
        } catch (MuseGadgetException expected) {
        }
        try {
            session.run();
            throw new AssertionError("second run accepted");
        } catch (MuseGadgetException e) {
            Check.isTrue(e.getMessage().contains("only run once"), "run once message");
        }
    }

    // -- In-memory fake VM ------------------------------------------------------

    /** One end of an in-memory WsConn pair; message boundaries are preserved. */
    static final class PipeEnd implements WsConn {
        final BlockingQueue<byte[]> inbox = new LinkedBlockingQueue<>();
        volatile boolean closed;
        PipeEnd peer;

        static PipeEnd[] pair() {
            PipeEnd a = new PipeEnd();
            PipeEnd b = new PipeEnd();
            a.peer = b;
            b.peer = a;
            return new PipeEnd[]{a, b};
        }

        @Override
        public void send(byte[] data) {
            if (closed || peer.closed) {
                throw new MuseGadgetException("websocket closed");
            }
            peer.inbox.add(data.clone());
        }

        @Override
        public byte[] receive() {
            while (true) {
                if (closed) {
                    throw new MuseGadgetException("websocket closed");
                }
                byte[] message;
                try {
                    message = inbox.poll(50, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new MuseGadgetException("interrupted while receiving", e);
                }
                if (message != null) {
                    return message;
                }
                if (peer.closed && inbox.isEmpty()) {
                    throw new MuseGadgetException("websocket closed");
                }
            }
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    /**
     * A minimal Muse VM: it runs the Noise responder handshake and
     * speaks the service envelope, so the client is exercised end to
     * end. Mirrors the fake VM in the Go tests.
     */
    static final class FakeVM {
        final BlockingQueue<Map<String, Object>> registers = new LinkedBlockingQueue<>();
        final BlockingQueue<Map<String, Object>> results = new LinkedBlockingQueue<>();
        final BlockingQueue<Map<String, Object>> chatReqs = new LinkedBlockingQueue<>();
        final BlockingQueue<Long> resets = new LinkedBlockingQueue<>();

        private WsConn conn;
        private CipherState send;
        private CipherState recv;
        private final NoiseFrameDecoder decoder = new NoiseFrameDecoder();
        private final MessageDecoder controlDecoder = new MessageDecoder();
        private long controlStreamId;
        private final Object writeLock = new Object();

        void serve(WsConn conn) {
            this.conn = conn;
            try {
                Responder responder = new Responder(null);
                responder.initialize();
                byte[] msg1 = conn.receive();
                byte[] msg2 = responder.readMessage1AndWriteMessage2(msg1);
                conn.send(msg2);
                byte[] msg3 = conn.receive();
                responder.readMessage3(msg3);
                CipherState[] split = responder.split();
                send = split[0];
                recv = split[1];
                while (true) {
                    byte[] raw = conn.receive();
                    byte[] plain = recv.decryptWithAD(new byte[0], raw);
                    byte[] reassembled = decoder.decode(plain);
                    if (reassembled == null) {
                        continue;
                    }
                    ServiceFrame frame = Transport.decodeRequestEnvelope(reassembled);
                    handleFrame(frame);
                }
            } catch (RuntimeException e) {
                // Connection ended or handshake failed: the VM goes away.
            }
        }

        private void sendFrame(ServiceFrame frame) {
            byte[] envelope = Transport.encodeResponseEnvelope(frame);
            List<byte[]> protoFrames = Framing.encodeNoiseFrames(envelope, null);
            synchronized (writeLock) {
                for (byte[] pf : protoFrames) {
                    byte[] ct = send.encryptWithAD(new byte[0], pf);
                    conn.send(ct);
                }
            }
        }

        private void handleFrame(ServiceFrame frame) {
            switch (frame.kind) {
                case "request" -> {
                    switch (frame.request.path) {
                        case LinkClient.CONTROL_PATH -> {
                            controlStreamId = frame.streamId;
                            ApplicationResponse response = new ApplicationResponse();
                            response.status = 200;
                            sendFrame(ServiceFrame.response(frame.streamId, response));
                        }
                        case LinkClient.CHAT_PATH -> {
                            Map<String, Object> body = WireJson.decodeMap(frame.request.body);
                            chatReqs.add(body);
                            ApplicationResponse response = new ApplicationResponse();
                            response.status = 200;
                            response.body = "{\"replied\":true}".getBytes(StandardCharsets.UTF_8);
                            response.endBody = true;
                            sendFrame(ServiceFrame.response(frame.streamId, response));
                        }
                        case "/chat/subscribe" -> {
                            ApplicationResponse response = new ApplicationResponse();
                            response.status = 200;
                            sendFrame(ServiceFrame.response(frame.streamId, response));
                            BodyChunk events = new BodyChunk();
                            events.data = "{\"type\":\"event\",\"n\":1}\n{\"type\":\"other\"}\n{\"type\":\"event\",\"n\":2}\n"
                                    .getBytes(StandardCharsets.UTF_8);
                            sendFrame(ServiceFrame.bodyChunk(frame.streamId, events));
                            BodyChunk end = new BodyChunk();
                            end.endBody = true;
                            sendFrame(ServiceFrame.bodyChunk(frame.streamId, end));
                        }
                        default -> {
                            ApplicationResponse response = new ApplicationResponse();
                            response.status = 404;
                            response.endBody = true;
                            sendFrame(ServiceFrame.response(frame.streamId, response));
                        }
                    }
                }
                case "body_chunk" -> {
                    if (frame.streamId == controlStreamId) {
                        for (Map<String, Object> message : controlDecoder.feed(frame.bodyChunk.data)) {
                            Object method = message.get("method");
                            if ("link.register".equals(method)) {
                                registers.add(WireJson.asMap(message.get("params")));
                                Obj reply = new Obj().set("id", message.get("id")).set("ok", true);
                                BodyChunk chunk = new BodyChunk();
                                chunk.data = LinkClient.encodeMessage(reply);
                                sendFrame(ServiceFrame.bodyChunk(frame.streamId, chunk));
                            } else if ("link.result".equals(method)) {
                                results.add(message);
                            }
                        }
                    }
                }
                case "reset" -> resets.add(frame.streamId);
                default -> {
                }
            }
        }

        /** Queues a raw control message to the client. */
        void sendControl(Map<String, Object> message) {
            BodyChunk chunk = new BodyChunk();
            chunk.data = LinkClient.encodeMessage(message);
            sendFrame(ServiceFrame.bodyChunk(controlStreamId, chunk));
        }
    }

    private static Map<String, Object> take(BlockingQueue<Map<String, Object>> queue, String what) {
        try {
            Map<String, Object> value = queue.poll(3, TimeUnit.SECONDS);
            if (value == null) {
                throw new AssertionError(what + ": timed out");
            }
            return value;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(what + ": interrupted");
        }
    }

    private static void sessionEndToEnd() {
        FakeVM vm = new FakeVM();
        WsTransport transport = (url, headers) -> {
            if (!"Bearer vm-token".equals(headers.get("Authorization"))) {
                throw new WsConnectException(401, "no");
            }
            PipeEnd[] pair = PipeEnd.pair();
            Thread vmThread = new Thread(() -> vm.serve(pair[1]));
            vmThread.setDaemon(true);
            vmThread.start();
            return pair[0];
        };
        DeviceDescription device = new DeviceDescription("homelink-000001", "testbox", "0.1.0", Map.of());
        Session session = new Session("unused", "test-vm", "vm-token", device, RUN_COMMAND_STUB,
                new Session.Options().url("ws://in-memory/v1/noise?vm_id=test-vm").wsTransport(transport));

        Outcome[] outcomeBox = new Outcome[1];
        RuntimeException[] errorBox = new RuntimeException[1];
        Thread runThread = new Thread(() -> {
            try {
                outcomeBox[0] = session.run();
            } catch (RuntimeException e) {
                errorBox[0] = e;
            }
        });
        runThread.setDaemon(true);
        runThread.start();

        session.waitRegistered(5000);
        Map<String, Object> params = take(vm.registers, "link.register");
        Check.eq("linux", params.get("platform"), "register platform");
        Check.eq("homehub", params.get("device_family"), "register device_family");
        Check.eq("homelink-000001", params.get("node_id"), "register node_id");
        Check.eq("linux", params.get("model_id"), "register model_id");

        // sendChat round trip.
        Map<String, Object> result = session.sendChat("hello Muse", "", "");
        Check.eq(Boolean.TRUE, result.get("ok"), "sendChat ok");
        Check.eq(200L, result.get("status"), "sendChat status");
        Map<String, Object> ack = LinkClient.acknowledgement(result);
        Check.eq(Boolean.TRUE, ack.get("replied"), "ack replied");
        Map<String, Object> chatBody = take(vm.chatReqs, "/chat/stream");
        Check.eq("hello Muse", chatBody.get("message"), "chat message");
        Check.eq("homelink-000001", chatBody.get("device_id"), "chat device_id");
        Check.eq("text", chatBody.get("output_modality"), "chat output_modality");

        // link.invoke for a real command.
        Map<String, Object> invoke = new LinkedHashMap<>();
        invoke.put("method", "link.invoke");
        invoke.put("id", "inv-1");
        invoke.put("command", "device.health");
        invoke.put("params", new LinkedHashMap<>());
        vm.sendControl(invoke);
        Map<String, Object> invokeResult = take(vm.results, "link.result");
        Check.eq("inv-1", invokeResult.get("id"), "invoke id");
        Check.eq(Boolean.TRUE, invokeResult.get("ok"), "invoke ok");
        Map<String, Object> payload = WireJson.asMap(invokeResult.get("payload"));
        Check.eq("0.1.0", payload.get("version"), "invoke payload version");

        // link.invoke with a non-string command.
        Map<String, Object> badInvoke = new LinkedHashMap<>();
        badInvoke.put("method", "link.invoke");
        badInvoke.put("id", "inv-2");
        badInvoke.put("command", new JNum("42"));
        vm.sendControl(badInvoke);
        Map<String, Object> badResult = take(vm.results, "link.result for bad command");
        Check.eq(Boolean.FALSE, badResult.get("ok"), "bad invoke ok");
        Check.eq("command must be a string", badResult.get("error"), "bad invoke error");

        // subscribeChat filters non-event records.
        ChatSubscription sub = session.subscribeChat("");
        List<Long> ns = new ArrayList<>();
        Map<String, Object> event;
        while ((event = sub.next()) != null) {
            Long n = WireJson.asInt64(event.get("n"));
            if (n != null) {
                ns.add(n);
            }
        }
        sub.close();
        Check.eq(List.of(1L, 2L), ns, "chat events");

        // The unpaired event ends the session.
        vm.sendControl(Map.of("event", "link.unpaired"));
        try {
            runThread.join(3000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted waiting for run()");
        }
        Check.isFalse(runThread.isAlive(), "session ended after unpaired");
        if (errorBox[0] != null) {
            throw new AssertionError("run() raised: " + errorBox[0]);
        }
        Check.eq(Outcome.UNPAIRED, outcomeBox[0], "run outcome");
    }

    private static byte[] slice(byte[] b, int from, int to) {
        byte[] out = new byte[to - from];
        System.arraycopy(b, from, out, 0, out.length);
        return out;
    }
}
