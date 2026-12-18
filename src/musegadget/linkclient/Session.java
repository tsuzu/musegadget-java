package musegadget.linkclient;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

import musegadget.MuseGadgetException;
import musegadget.noise.CipherState;
import musegadget.noise.DecryptedFrame;
import musegadget.noise.EncryptedFrames;
import musegadget.noise.Header;
import musegadget.noise.Initiator;
import musegadget.noise.Transport;
import musegadget.streaming.Streaming;
import musegadget.streaming.StreamingRequest;
import musegadget.streaming.StreamingSession;
import musegadget.voicecall.VoiceCall;
import musegadget.wirejson.Obj;
import musegadget.wirejson.WireJson;

/**
 * One control session with a Muse VM. It can only run once. Mirrors
 * linkclient.Session in the Go port.
 *
 * <p>Go's {@code context.Context} parameters are replaced by blocking
 * calls with timeout parameters (0 = the package default) and by
 * {@link #close()}, which stops a running {@link #run()} and makes it
 * return {@link Outcome#STOPPED}.
 */
public final class Session implements StreamingSession, VoiceCall.VoiceTransport {

    /** Configures a Session; the Go port's Option functions as fluent setters. */
    public static final class Options {
        private boolean registerDevice = true;
        private String appId = "";
        private String urlOverride;
        private WsTransport wsTransport;
        private Semaphore invokeSlots;

        /** Skips the control stream and link.register, preserving another connection's registration for the same device. */
        public Options registerDevice(boolean register) {
            this.registerDevice = register;
            return this;
        }

        /** Sets the voice app identity for the connection URL. */
        public Options appId(String appId) {
            this.appId = appId;
            return this;
        }

        /** Overrides the computed wss URL (tests and fake VMs). */
        public Options url(String url) {
            this.urlOverride = url;
            return this;
        }

        /** Overrides the WebSocket transport (tests use an in-memory one). */
        public Options wsTransport(WsTransport transport) {
            this.wsTransport = transport;
            return this;
        }

        /**
         * Shares the invoke semaphore (the service passes one across
         * sessions, so a running command keeps its slot across
         * reconnects).
         */
        public Options invokeSlots(Semaphore slots) {
            if (slots != null) {
                this.invokeSlots = slots;
            }
            return this;
        }
    }

    /** One request's worth of encrypted frames, ready to write. */
    @FunctionalInterface
    interface EncryptRequest {
        EncryptedFrames encrypt();
    }

    /** An inbound frame consumer registered for one stream id. */
    interface FrameHandler {
        void onFrame(DecryptedFrame frame);

        void fail(RuntimeException error);
    }

    private static final FrameHandler NO_HANDLER = new FrameHandler() {
        @Override
        public void onFrame(DecryptedFrame frame) {
        }

        @Override
        public void fail(RuntimeException error) {
        }
    };

    private final String url;
    private final String token;
    private final DeviceDescription device;
    private final RunCommandFunc runCommand;
    private final boolean registerDevice;
    private final WsTransport wsTransport;
    private final Semaphore invokeSlots;

    private final ReentrantLock mu = new ReentrantLock();
    private boolean used;
    private boolean closed;
    private boolean running;
    private WsConn ws;
    private Transport transport;
    private long controlStream;
    private String registerId;
    private Instant registeredAt;
    private boolean chatSubscribed;
    private volatile boolean stopRequested;
    private volatile RuntimeException registrationErr;

    private final ReentrantLock sendMu = new ReentrantLock();
    private final ReentrantLock requestsMu = new ReentrantLock();
    private final Map<Long, FrameHandler> requests = new HashMap<>();
    private final Map<Long, HttpStream.Impl> streams = new HashMap<>();

    private final CountDownLatch transportReady = new CountDownLatch(1);
    private final CountDownLatch registrationChanged = new CountDownLatch(1);
    private final CountDownLatch done = new CountDownLatch(1);
    private final AtomicBoolean tornDown = new AtomicBoolean();

    /** Creates a session for one VM with default options. */
    public Session(String noiseHost, String vmId, String vmAuthToken, DeviceDescription device,
            RunCommandFunc runCommand) {
        this(noiseHost, vmId, vmAuthToken, device, runCommand, new Options());
    }

    /** Creates a session for one VM. */
    public Session(String noiseHost, String vmId, String vmAuthToken, DeviceDescription device,
            RunCommandFunc runCommand, Options options) {
        this.token = vmAuthToken;
        this.device = device;
        this.runCommand = runCommand;
        this.registerDevice = options.registerDevice;
        this.invokeSlots = options.invokeSlots != null
                ? options.invokeSlots
                : new Semaphore(LinkClient.MAX_CONCURRENT_INVOKES, true);
        this.wsTransport = options.wsTransport != null ? options.wsTransport : new JdkWsTransport();
        if (options.urlOverride != null && !options.urlOverride.isEmpty()) {
            this.url = options.urlOverride;
        } else {
            this.url = LinkClient.noiseURL(noiseHost, vmId,
                    options.appId != null ? options.appId : "");
        }
    }

    /** When link.register was acknowledged, if it was. */
    public Instant registeredAt() {
        mu.lock();
        try {
            return registeredAt;
        } finally {
            mu.unlock();
        }
    }

    /** Whether a chat subscription is active. */
    public boolean chatSubscribed() {
        mu.lock();
        try {
            return chatSubscribed;
        } finally {
            mu.unlock();
        }
    }

    void setChatSubscribed(boolean v) {
        mu.lock();
        try {
            chatSubscribed = v;
        } finally {
            mu.unlock();
        }
    }

    private boolean isClosed() {
        mu.lock();
        try {
            return closed;
        } finally {
            mu.unlock();
        }
    }

    private boolean isRunning() {
        mu.lock();
        try {
            return running;
        } finally {
            mu.unlock();
        }
    }

    /**
     * The session's Noise transport (null before the handshake). Part
     * of {@link StreamingSession}.
     */
    @Override
    public Transport transport() {
        mu.lock();
        try {
            return transport;
        } finally {
            mu.unlock();
        }
    }

    /** Removes a request handler; part of {@link StreamingSession}. */
    @Override
    public void unregisterRequest(long streamId) {
        requestsMu.lock();
        try {
            requests.remove(streamId);
        } finally {
            requestsMu.unlock();
        }
    }

    void removeStream(long streamId) {
        requestsMu.lock();
        try {
            streams.remove(streamId);
        } finally {
            requestsMu.unlock();
        }
    }

    /**
     * Connects, registers and serves until the connection ends or
     * {@link #close()} is called. Abnormal endings raise a
     * MuseGadgetException (the Go port returns them as errors with
     * outcome CLOSED).
     */
    public Outcome run() {
        mu.lock();
        try {
            if (used) {
                throw new MuseGadgetException("a LinkSession can only run once");
            }
            used = true;
        } finally {
            mu.unlock();
        }
        try {
            WsConn conn;
            try {
                conn = openConnection();
            } catch (WsConnectException e) {
                if (e.statusCode != null && (e.statusCode == 401 || e.statusCode == 403)) {
                    LinkClient.log("VM refused connection: HTTP " + e.statusCode);
                    return e.statusCode == 401 ? Outcome.AUTH_REJECTED : Outcome.FORBIDDEN;
                }
                throw e;
            }
            mu.lock();
            try {
                ws = conn;
            } finally {
                mu.unlock();
            }
            Transport newTransport = handshake(conn);
            mu.lock();
            try {
                transport = newTransport;
                running = true;
            } finally {
                mu.unlock();
            }
            if (registerDevice) {
                openControlStream();
            }
            transportReady.countDown();
            return readLoop();
        } finally {
            teardown();
        }
    }

    /**
     * Stops a running session: run() returns {@link Outcome#STOPPED}.
     * This replaces the Go port's context cancellation.
     */
    public void close() {
        stopRequested = true;
        mu.lock();
        WsConn conn = ws;
        mu.unlock();
        if (conn != null) {
            conn.close();
        }
    }

    private void teardown() {
        if (!tornDown.compareAndSet(false, true)) {
            return;
        }
        WsConn conn;
        mu.lock();
        try {
            running = false;
            closed = true;
            registeredAt = null;
            conn = ws;
        } finally {
            mu.unlock();
        }
        transportReady.countDown();
        registrationChanged.countDown();
        requestsMu.lock();
        try {
            for (FrameHandler handler : requests.values()) {
                handler.fail(new MuseGadgetException("session ended"));
            }
            requests.clear();
            for (HttpStream.Impl stream : streams.values()) {
                stream.fail(new MuseGadgetException("session ended"));
            }
            streams.clear();
        } finally {
            requestsMu.unlock();
        }
        if (conn != null) {
            conn.close();
        }
        done.countDown();
    }

    /** Dials the WebSocket with the per-VM bearer. */
    private WsConn openConnection() {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Authorization", "Bearer " + token);
        headers.put("User-Agent", LinkClient.userAgent());
        return wsTransport.connect(url, headers);
    }

    private Transport handshake(WsConn conn) {
        // The Go port bounds the handshake with a 20 s read deadline;
        // WsConn has no deadline knob, so the reads here are unbounded
        // (the JDK transport bounds the upgrade itself).
        Initiator initiator = new Initiator();
        initiator.initialize();
        byte[] msg1 = initiator.writeMessage1();
        conn.send(msg1);
        byte[] msg2 = conn.receive();
        initiator.readMessage2(msg2);
        // The bearer already authenticated us at the upgrade; message 3
        // carries an empty payload.
        byte[] msg3 = initiator.writeMessage3();
        conn.send(msg3);
        CipherState[] split = initiator.split();
        LinkClient.log("Noise session established");
        return new Transport(split[0], split[1]);
    }

    private void openControlStream() {
        EncryptedFrames encrypted = sendEncryptedInternal(
                () -> transport().startStreamRequest("POST", LinkClient.CONTROL_PATH, null, null), null);
        String newRegisterId = LinkClient.newUUID();
        mu.lock();
        try {
            controlStream = encrypted.streamId;
            registerId = newRegisterId;
        } finally {
            mu.unlock();
        }
        Obj message = device.registerMessage(newRegisterId);
        byte[] encoded = LinkClient.encodeMessage(message);
        if (encoded.length > LinkClient.MAX_CONTROL_MESSAGE_BYTES) {
            throw new MuseGadgetException("link.register exceeds the VM's control message budget");
        }
        sendControl(message);
        LinkClient.log("sent link.register as " + device.nodeId);
    }

    /** Sends one control message on the control stream. */
    public void sendControl(Object message) {
        if (!registerDevice) {
            throw new MuseGadgetException("no device control stream on this session");
        }
        byte[] encoded = LinkClient.encodeMessage(message);
        mu.lock();
        long streamId = controlStream;
        mu.unlock();
        sendEncrypted(() -> transport().encryptBodyChunk(streamId, encoded, null, false), null);
    }

    /**
     * Runs encrypt under the send lock (acquired BEFORE encrypting, so
     * concurrent requests and cancelled sends cannot reorder
     * ciphertext), writes the frames, and returns encrypt's error. A
     * failed send fails the whole session: delivery is ambiguous and
     * the cipher state is never reused. Part of {@link StreamingSession}.
     */
    @Override
    public void sendEncrypted(Callable<List<byte[]>> encrypt, StreamingSession.Check check) {
        sendEncryptedInternal(() -> {
            List<byte[]> frames;
            try {
                frames = encrypt.call();
            } catch (MuseGadgetException e) {
                throw e;
            } catch (Exception e) {
                throw new MuseGadgetException("encryption failed", e);
            }
            EncryptedFrames result = new EncryptedFrames();
            result.frames = frames;
            return result;
        }, check);
    }

    EncryptedFrames sendEncryptedInternal(EncryptRequest encrypt, StreamingSession.Check check) {
        sendMu.lock();
        try {
            if (isClosed()) {
                throw new MuseGadgetException("session closed");
            }
            if (check != null) {
                check.run();
            }
            EncryptedFrames result;
            try {
                result = encrypt.encrypt();
            } catch (RuntimeException e) {
                failSendLocked();
                throw e;
            }
            mu.lock();
            WsConn conn = ws;
            mu.unlock();
            try {
                for (byte[] frame : result.frames) {
                    conn.send(frame);
                }
            } catch (RuntimeException e) {
                failSendLocked();
                throw e;
            }
            return result;
        } finally {
            sendMu.unlock();
        }
    }

    /** Marks the session closed and fails all pending work. Callers hold the send lock. */
    private void failSendLocked() {
        WsConn conn;
        mu.lock();
        try {
            closed = true;
            running = false;
            conn = ws;
        } finally {
            mu.unlock();
        }
        requestsMu.lock();
        try {
            for (FrameHandler handler : requests.values()) {
                handler.fail(new MuseGadgetException("send failed"));
            }
            for (HttpStream.Impl stream : streams.values()) {
                stream.fail(new MuseGadgetException("send failed"));
            }
        } finally {
            requestsMu.unlock();
        }
        if (conn != null) {
            conn.close();
        }
    }

    /**
     * Waits for the authenticated upgrade, Noise handshake and receive
     * loop (at most the handshake timeout, as in the Go port).
     */
    public void waitTransportReady(long timeoutMs) {
        awaitLatch(transportReady, timeoutMs);
        if (isClosed() || transport() == null) {
            throw new MuseGadgetException("Noise transport did not become ready");
        }
    }

    /** Waits for the registration ACK, not merely an open WebSocket. */
    public void waitRegistered(long timeoutMs) {
        if (!registerDevice) {
            throw new MuseGadgetException("device registration is disabled on this session");
        }
        awaitLatch(registrationChanged, timeoutMs);
        mu.lock();
        try {
            if (registrationErr != null) {
                throw registrationErr;
            }
            if (closed || registeredAt == null) {
                throw new MuseGadgetException("session ended before registration");
            }
        } finally {
            mu.unlock();
        }
    }

    private void awaitLatch(CountDownLatch latch, long timeoutMs) {
        long effective = timeoutMs > 0
                ? Math.min(timeoutMs, LinkClient.HANDSHAKE_TIMEOUT_MS)
                : LinkClient.HANDSHAKE_TIMEOUT_MS;
        boolean signalled;
        try {
            signalled = latch.await(effective, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new MuseGadgetException("interrupted while waiting", e);
        }
        if (!signalled) {
            throw new MuseGadgetException("context deadline exceeded");
        }
    }

    private Outcome readLoop() {
        MessageDecoder decoder = new MessageDecoder();
        WsConn conn;
        mu.lock();
        try {
            conn = ws;
        } finally {
            mu.unlock();
        }
        while (true) {
            byte[] raw;
            try {
                raw = conn.receive();
            } catch (RuntimeException e) {
                if (stopRequested) {
                    return Outcome.STOPPED;
                }
                LinkClient.log("control connection closed: " + e.getMessage());
                return Outcome.CLOSED;
            }
            DecryptedFrame frame = transport().decryptFrame(raw);
            if (frame == null) {
                continue;
            }
            mu.lock();
            long controlStreamId = controlStream;
            mu.unlock();
            if (!registerDevice || frame.streamId != controlStreamId) {
                HttpStream.Impl stream;
                FrameHandler handler;
                requestsMu.lock();
                try {
                    stream = streams.get(frame.streamId);
                    if (stream != null) {
                        handler = null;
                    } else {
                        handler = requests.getOrDefault(frame.streamId, NO_HANDLER);
                    }
                } finally {
                    requestsMu.unlock();
                }
                if (stream != null) {
                    if (!stream.onFrame(frame)) {
                        stream.resetRequested = true;
                        long streamId = frame.streamId;
                        Thread t = new Thread(() -> resetStream(streamId));
                        t.setDaemon(true);
                        t.start();
                    }
                } else {
                    handler.onFrame(frame);
                }
                continue;
            }
            if ("reset".equals(frame.kind)) {
                LinkClient.log("control stream reset: " + frame.reset.reason);
                return Outcome.CLOSED;
            }
            byte[] data;
            boolean ended;
            if ("response".equals(frame.kind)) {
                int status = frame.response.status;
                if (status < 200 || status >= 300) {
                    LinkClient.log("/link-control refused: HTTP " + status);
                    if (status == 403) {
                        return Outcome.FORBIDDEN;
                    }
                    return Outcome.CLOSED;
                }
                data = frame.response.body;
                ended = frame.response.endBody;
            } else {
                data = frame.bodyChunk != null ? frame.bodyChunk.data : null;
                ended = frame.bodyChunk != null && frame.bodyChunk.endBody;
            }
            List<Map<String, Object>> messages = decoder.feed(data);
            for (Map<String, Object> message : messages) {
                Outcome outcome = handleMessage(message);
                if (outcome != null) {
                    return outcome;
                }
            }
            if (ended) {
                LinkClient.log("control stream ended by VM");
                return Outcome.CLOSED;
            }
        }
    }

    /** Returns an outcome when the message ends the session, else null. */
    private Outcome handleMessage(Map<String, Object> message) {
        mu.lock();
        String currentRegisterId = registerId;
        mu.unlock();
        Object id = message.get("id");
        if (currentRegisterId != null && !currentRegisterId.isEmpty()
                && currentRegisterId.equals(id)) {
            if (!message.containsKey("method") || message.get("method") == null) {
                if (WireJson.truthy(message.get("error")) || Boolean.FALSE.equals(message.get("ok"))) {
                    registrationErr = new MuseGadgetException("link registration rejected");
                    registrationChanged.countDown();
                    LinkClient.log("link.register rejected");
                    return Outcome.FORBIDDEN;
                }
                mu.lock();
                try {
                    registeredAt = Instant.now();
                } finally {
                    mu.unlock();
                }
                registrationChanged.countDown();
                LinkClient.log("registered with the Muse");
                return null;
            }
        }
        Object event = message.get("event");
        if ("link.unpaired".equals(event) || "node.unpaired".equals(event)) {
            LinkClient.log("the Muse removed this device");
            return Outcome.UNPAIRED;
        }
        if ("link.invoke".equals(message.get("method"))) {
            Thread t = new Thread(() -> invoke(message));
            t.setDaemon(true);
            t.start();
        }
        return null;
    }

    private void invoke(Map<String, Object> message) {
        Object idValue = message.get("id");
        if (!WireJson.truthy(idValue)) {
            return;
        }
        Object invokeId = idValue;
        Object commandValue = message.get("command");
        String command;
        boolean isString;
        if (!WireJson.truthy(commandValue)) {
            command = "";
            isString = true;
        } else if (commandValue instanceof String s) {
            command = s;
            isString = true;
        } else {
            command = null;
            isString = false;
        }
        if (!isString) {
            try {
                sendControl(resultMessage(invokeId,
                        Map.of("ok", false, "error", "command must be a string")));
            } catch (RuntimeException ignored) {
                // Go ignores the send error here too.
            }
            return;
        }
        Map<String, Object> params = WireJson.asMap(message.get("params"));
        if (params == null) {
            params = new LinkedHashMap<>();
        }
        Long timeoutMs = timeoutValue(message.get("timeout_ms"));

        boolean acquired = false;
        while (!acquired) {
            if (done.getCount() == 0) {
                return;
            }
            try {
                acquired = invokeSlots.tryAcquire(50, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        try {
            Map<String, Object> result;
            try {
                result = runCommand.run(command, params, timeoutMs);
                // The result must be encodable, as the Go port checks.
                LinkClient.encodeMessage(resultMessage(invokeId, result));
            } catch (RuntimeException e) {
                result = new LinkedHashMap<>();
                result.put("ok", false);
                result.put("error", "command failed");
            }
            try {
                sendControl(resultMessage(invokeId, result));
            } catch (RuntimeException ignored) {
                // Go ignores the send error here too.
            }
        } finally {
            invokeSlots.release();
        }
    }

    /**
     * Builds a link.result control message in the reference's key
     * order: method, id, then the result's own keys (ok, then payload
     * or error, then any others sorted).
     */
    static Obj resultMessage(Object invokeId, Map<String, Object> result) {
        Obj message = new Obj()
                .set("method", "link.result")
                .set("id", invokeId);
        List<String> ordered = new ArrayList<>();
        for (String preferred : List.of("ok", "payload", "error")) {
            if (result.containsKey(preferred)) {
                ordered.add(preferred);
            }
        }
        List<String> rest = new ArrayList<>();
        for (String k : result.keySet()) {
            if (!k.equals("ok") && !k.equals("payload") && !k.equals("error")) {
                rest.add(k);
            }
        }
        rest.sort(null);
        ordered.addAll(rest);
        for (String k : ordered) {
            message.set(k, result.get(k));
        }
        return message;
    }

    private static Long timeoutValue(Object v) {
        if (!WireJson.truthy(v)) {
            return null;
        }
        Double f = WireJson.asFloat64(v);
        if (f != null) {
            return (long) f.doubleValue();
        }
        return null;
    }

    // -- Buffered HTTP requests (the Go port's http.go) ----------------------

    /** Collects the response to one request stream. */
    private static final class PendingRequest implements FrameHandler {
        final CountDownLatch doneLatch = new CountDownLatch(1);
        private final ReentrantLock lock = new ReentrantLock();
        private boolean finished;
        private int status;
        private final ByteArrayOutputStream body = new ByteArrayOutputStream();
        private RuntimeException error;

        @Override
        public void fail(RuntimeException err) {
            lock.lock();
            try {
                if (finished) {
                    return;
                }
                finished = true;
                error = err;
                doneLatch.countDown();
            } finally {
                lock.unlock();
            }
        }

        @Override
        public void onFrame(DecryptedFrame frame) {
            lock.lock();
            try {
                if (finished) {
                    return;
                }
                if ("reset".equals(frame.kind)) {
                    failLocked(new MuseGadgetException("stream reset: " + frame.reset.reason));
                    return;
                }
                byte[] data;
                boolean ended;
                if ("response".equals(frame.kind)) {
                    if (status != 0 || frame.response.status < 100 || frame.response.status > 599) {
                        failLocked(new MuseGadgetException("invalid or duplicate response head"));
                        return;
                    }
                    status = frame.response.status;
                    data = frame.response.body;
                    ended = frame.response.endBody;
                } else if ("body_chunk".equals(frame.kind) && status != 0) {
                    data = frame.bodyChunk.data;
                    ended = frame.bodyChunk.endBody;
                } else {
                    failLocked(new MuseGadgetException("response body before head"));
                    return;
                }
                if (body.size() + (data != null ? data.length : 0) > LinkClient.MAX_RESPONSE_BYTES) {
                    failLocked(new MuseGadgetException("response too large"));
                    return;
                }
                if (data != null) {
                    body.write(data, 0, data.length);
                }
                if (ended) {
                    finished = true;
                    doneLatch.countDown();
                }
            } finally {
                lock.unlock();
            }
        }

        private void failLocked(RuntimeException err) {
            finished = true;
            error = err;
            doneLatch.countDown();
        }

        int status() {
            lock.lock();
            try {
                return status;
            } finally {
                lock.unlock();
            }
        }

        byte[] body() {
            lock.lock();
            try {
                return body.toByteArray();
            } finally {
                lock.unlock();
            }
        }

        RuntimeException error() {
            lock.lock();
            try {
                return error;
            } finally {
                lock.unlock();
            }
        }
    }

    /** Adds the headers every device-originated HTTP request carries: a request id and the app id. */
    private List<Header> httpHeaders(List<Header> headers) {
        List<Header> out = new ArrayList<>();
        if (headers != null) {
            out.addAll(headers);
        }
        out.add(new Header("x-request-id", LinkClient.newUUID()));
        out.add(new Header("x-app-id", LinkClient.APP_ID));
        return out;
    }

    /**
     * Performs a buffered request for small JSON replies, including
     * call cleanup. The result is {"ok", "status", "response"}.
     * A timeoutMs of 0 uses the 60 s request timeout.
     */
    public Map<String, Object> request(String method, String path, byte[] body,
            List<Header> headers, long timeoutMs) {
        if (timeoutMs == 0) {
            timeoutMs = LinkClient.REQUEST_TIMEOUT_MS;
        }
        return doRequest(method, path, body, headers, timeoutMs);
    }

    private Map<String, Object> doRequest(String method, String path, byte[] body,
            List<Header> headers, long timeout) {
        int bodyLen = body != null ? body.length : 0;
        boolean uploadInParts = bodyLen > LinkClient.MAX_INLINE_REQUEST_BYTES;
        PendingRequest pending = new PendingRequest();
        long[] streamIdBox = new long[1];
        boolean[] haveStream = {false};

        EncryptRequest encrypt = () -> {
            EncryptedFrames encrypted = uploadInParts
                    ? transport().startStreamRequest(method, path, null, headers)
                    : transport().encryptHTTPRequest(method, path, body, null, headers);
            streamIdBox[0] = encrypted.streamId;
            haveStream[0] = true;
            requestsMu.lock();
            try {
                requests.put(encrypted.streamId, pending);
            } finally {
                requestsMu.unlock();
            }
            return encrypted;
        };

        boolean completed = false;
        try {
            sendEncryptedInternal(encrypt, null);
            if (uploadInParts) {
                for (int offset = 0; offset < bodyLen; offset += LinkClient.REQUEST_CHUNK_BYTES) {
                    int end = Math.min(offset + LinkClient.REQUEST_CHUNK_BYTES, bodyLen);
                    byte[] part = Arrays.copyOfRange(body, offset, end);
                    boolean last = end == bodyLen;
                    long streamId = streamIdBox[0];
                    sendEncrypted(() -> transport().encryptBodyChunk(streamId, part, null, last), null);
                }
            }
            boolean finished;
            try {
                finished = pending.doneLatch.await(timeout, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new MuseGadgetException("interrupted while waiting for response", e);
            }
            if (!finished) {
                throw new MuseGadgetException("context deadline exceeded");
            }
            if (pending.error() != null) {
                throw pending.error();
            }
            completed = true;
            int status = pending.status();
            byte[] response = pending.body();
            Object decoded = null;
            if (response.length > 0) {
                try {
                    decoded = WireJson.decode(response);
                } catch (RuntimeException e) {
                    decoded = truncateRunes(toValidUTF8(response), 2000);
                }
            }
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("ok", status >= 200 && status < 300);
            result.put("status", (long) status);
            result.put("response", decoded);
            return result;
        } finally {
            if (haveStream[0]) {
                requestsMu.lock();
                try {
                    requests.remove(streamIdBox[0]);
                } finally {
                    requestsMu.unlock();
                }
            }
            if (!completed && haveStream[0] && !isClosed()) {
                // Best-effort reset, bounded at 1 s as in the Go port.
                long streamId = streamIdBox[0];
                Thread t = new Thread(() -> {
                    try {
                        sendEncrypted(() -> transport().encryptReset(streamId, "request ended"), null);
                    } catch (RuntimeException ignored) {
                    }
                });
                t.setDaemon(true);
                t.start();
                try {
                    t.join(1000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    private static String toValidUTF8(byte[] bytes) {
        // The Java decoder replaces malformed input with U+FFFD, like
        // strings.ToValidUTF8 in the Go port.
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static String truncateRunes(String s, int n) {
        int count = 0;
        int i = 0;
        while (i < s.length()) {
            if (count == n) {
                return s.substring(0, i);
            }
            i += Character.charCount(s.codePointAt(i));
            count++;
        }
        return s;
    }

    // -- Device-originated chat requests -------------------------------------

    /**
     * Posts a user message to the Muse as coming from this device.
     * sessionId targets a side chat; empty goes to the main chat.
     * outputModality defaults to "text" when empty.
     */
    public Map<String, Object> sendChat(String message, String sessionId, String outputModality) {
        if (outputModality == null || outputModality.isEmpty()) {
            outputModality = "text";
        }
        Obj body = new Obj()
                .set("message", message)
                .set("output_modality", outputModality)
                .set("device_id", device.nodeId);
        if (sessionId != null && !sessionId.isEmpty()) {
            body.set("session_id", sessionId);
        }
        return postChat(body);
    }

    /**
     * Posts a WAV voice note, optionally with instructions in message.
     * outputModality is sent only when non-empty.
     */
    public Map<String, Object> sendVoice(byte[] wavBytes, String sessionId, String message,
            String outputModality) {
        if (wavBytes == null || wavBytes.length == 0 || wavBytes.length > LinkClient.MAX_VOICE_BYTES) {
            throw new MuseGadgetException("voice note must contain at most 2 MiB of WAV audio");
        }
        if (message == null) {
            message = "";
        }
        List<Object> items = new ArrayList<>();
        if (!message.trim().isEmpty()) {
            items.add(new Obj().set("type", "text").set("text", message));
        }
        items.add(new Obj()
                .set("type", "file")
                .set("mime_type", "audio/wav")
                .set("filename", "voice_note.wav")
                .set("data_base64", Base64.getEncoder().encodeToString(wavBytes)));
        Obj body = new Obj()
                .set("message", message)
                .set("device_id", device.nodeId)
                .set("items", items);
        if (sessionId != null && !sessionId.isEmpty()) {
            body.set("session_id", sessionId);
        }
        if (outputModality != null && !outputModality.isEmpty()) {
            body.set("output_modality", outputModality);
        }
        return postChat(body);
    }

    /** Posts a picture for Muse to look at, with message as its text. */
    public Map<String, Object> sendImage(byte[] imageBytes, String mimeType, String sessionId,
            String message, String filename, String outputModality) {
        LinkClient.checkImage(imageBytes, mimeType);
        if (outputModality == null || outputModality.isEmpty()) {
            outputModality = "text";
        }
        if (message == null) {
            message = "";
        }
        Obj image = new Obj()
                .set("type", "image")
                .set("mime_type", mimeType)
                .set("data_base64", Base64.getEncoder().encodeToString(imageBytes));
        if (filename != null && !filename.isEmpty()) {
            image.set("filename", filename);
        }
        List<Object> items = new ArrayList<>();
        if (!message.trim().isEmpty()) {
            items.add(new Obj().set("type", "text").set("text", message));
        }
        items.add(image);
        Obj body = new Obj()
                .set("message", message)
                .set("output_modality", outputModality)
                .set("device_id", device.nodeId)
                .set("items", items);
        if (sessionId != null && !sessionId.isEmpty()) {
            body.set("session_id", sessionId);
        }
        return postChat(body);
    }

    private Map<String, Object> postChat(Obj requestBody) {
        if (!isRunning()) {
            throw new MuseGadgetException("Muse session is not connected");
        }
        byte[] encoded = WireJson.marshal(requestBody);
        return doRequest("POST", LinkClient.CHAT_PATH, encoded,
                httpHeaders(List.of(new Header("Content-Type", "application/json"))),
                LinkClient.REQUEST_TIMEOUT_MS);
    }

    // -- HTTP response streams -------------------------------------------------

    void resetStream(long streamId) {
        if (!isRunning()) {
            return;
        }
        try {
            sendEncrypted(() -> transport().encryptReset(streamId, "consumer closed"), null);
        } catch (RuntimeException e) {
            LinkClient.log("could not cancel closed Muse stream: " + e.getMessage());
        }
    }

    /**
     * Opens a bounded HTTP response stream; the response status and
     * headers are available on the returned stream. Closing it cancels
     * its request. Consumers read chunks without holding up the control
     * stream. A maxBufferBytes of 0 uses the 1 MiB default.
     */
    public HttpStream streamHTTP(String method, String path, byte[] body,
            List<Header> headers, int maxBufferBytes) {
        if (maxBufferBytes == 0) {
            maxBufferBytes = LinkClient.MAX_STREAM_BUFFER_BYTES;
        }
        if (!isRunning()) {
            throw new MuseGadgetException("Muse session is not connected");
        }
        HttpStream.Impl impl = new HttpStream.Impl(maxBufferBytes);
        long[] streamIdBox = new long[1];
        sendEncryptedInternal(() -> {
            EncryptedFrames encrypted = transport().encryptHTTPRequest(
                    method, path, body, null, httpHeaders(headers));
            streamIdBox[0] = encrypted.streamId;
            requestsMu.lock();
            try {
                streams.put(encrypted.streamId, impl);
            } finally {
                requestsMu.unlock();
            }
            return encrypted;
        }, null);
        HttpStream handle = new HttpStream(impl, this, streamIdBox[0]);
        try {
            impl.ready(LinkClient.REQUEST_TIMEOUT_MS);
        } catch (RuntimeException e) {
            handle.close();
            throw e;
        }
        return handle;
    }

    /** Looks up the side chat sessionId without reading its events. */
    public SideChat openSideChat(String sessionId) {
        String path = "/chat/subscribe";
        byte[] body = WireJson.marshal(new Obj().set("session_id", sessionId));
        HttpStream stream = streamHTTP("POST", path, body, List.of(
                new Header("Content-Type", "application/json"),
                new Header("Accept", "application/x-ndjson")), LinkClient.MAX_STREAM_BUFFER_BYTES);
        try {
            if (stream.status() >= 200 && stream.status() < 300) {
                return new SideChat(sessionId, true);
            }
            if (stream.status() == 404) {
                return new SideChat(sessionId, false);
            }
            throw new HttpStreamError(stream.status(), path);
        } finally {
            stream.close();
        }
    }

    /**
     * Subscribes to Muse chat events (NDJSON). Only events (JSON
     * objects with type == "event") are delivered.
     */
    public ChatSubscription subscribeChat(String sessionId) {
        String path = "/chat/subscribe";
        Obj bodyObj = new Obj();
        if (sessionId != null && !sessionId.isEmpty()) {
            bodyObj.set("session_id", sessionId);
        }
        HttpStream stream = streamHTTP("POST", path, WireJson.marshal(bodyObj), List.of(
                new Header("Content-Type", "application/json"),
                new Header("Accept", "application/x-ndjson")), LinkClient.MAX_STREAM_BUFFER_BYTES);
        if (stream.status() < 200 || stream.status() >= 300) {
            int status = stream.status();
            stream.close();
            throw new HttpStreamError(status, path);
        }
        setChatSubscribed(true);
        return new ChatSubscription(stream, this);
    }

    /**
     * Opens the MP3 stream for a voice-modality assistant reply, with
     * the legacy path fallback on 404.
     */
    public HttpStream streamTTS(String messageId) {
        String encodedId = LinkClient.quoteURIComponent(messageId, LinkClient.URI_COMPONENT_SAFE);
        for (String prefix : List.of("/api/voice/tts-stream", "/voice/tts-stream")) {
            String path = prefix + "?message_id=" + encodedId;
            HttpStream stream = streamHTTP("GET", path, null, List.of(
                    new Header("Accept", "audio/mpeg")), LinkClient.MAX_TTS_BUFFER_BYTES);
            if (stream.status() == 404 && prefix.equals("/api/voice/tts-stream")) {
                stream.close();
                continue;
            }
            if (stream.status() < 200 || stream.status() >= 300) {
                int status = stream.status();
                stream.close();
                throw new HttpStreamError(status, prefix);
            }
            return stream;
        }
        throw new MuseGadgetException("unreachable");
    }

    /**
     * Opens a duplex streaming request on the session, as
     * musegadget.streaming consumers use it.
     */
    public StreamingRequest streamRequest(String method, String path, List<Header> headers,
            int maxBufferBytes, int maxBufferChunks) {
        if (maxBufferBytes == 0) {
            maxBufferBytes = Streaming.MAX_BUFFER_BYTES;
        }
        if (maxBufferChunks == 0) {
            maxBufferChunks = Streaming.MAX_BUFFER_CHUNKS;
        }
        if (maxBufferBytes < 1 || maxBufferChunks < 1) {
            throw new MuseGadgetException("stream limits must be positive");
        }
        StreamingRequest[] streamBox = new StreamingRequest[1];
        int bufferBytes = maxBufferBytes;
        int bufferChunks = maxBufferChunks;
        try {
            sendEncryptedInternal(() -> {
                EncryptedFrames encrypted = transport().startStreamRequest(method, path, null, headers);
                StreamingRequest stream = new StreamingRequest(
                        this, encrypted.streamId, bufferBytes, bufferChunks);
                streamBox[0] = stream;
                requestsMu.lock();
                try {
                    requests.put(encrypted.streamId, new FrameHandler() {
                        @Override
                        public void onFrame(DecryptedFrame frame) {
                            stream.onFrame(frame);
                        }

                        @Override
                        public void fail(RuntimeException error) {
                            stream.fail(error);
                        }
                    });
                } finally {
                    requestsMu.unlock();
                }
                return encrypted;
            }, null);
        } catch (RuntimeException e) {
            if (streamBox[0] != null) {
                unregisterRequest(streamBox[0].streamId);
            }
            throw e;
        }
        return streamBox[0];
    }
}
