package musegadget.voicecall;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import musegadget.MuseGadgetException;
import musegadget.linkclient.Session;
import musegadget.noise.Header;
import musegadget.streaming.NDJSONReader;
import musegadget.streaming.Streaming;
import musegadget.streaming.StreamingRequest;
import musegadget.wirejson.Obj;
import musegadget.wirejson.WireJson;

/**
 * One bounded, half-duplex-by-default realtime voice call over Noise.
 * Port of voice_call.py in the reference muse-gadget-sdk, adapted to
 * blocking threads (the Java port's convention in place of asyncio).
 *
 * <p>The call rides its own link session (app id {@code hatch-web},
 * device registration skipped — see
 * {@code musegadget.service.Service#openVoiceSession()}), so the
 * registered control session and its device commands stay up during a
 * call. No device commands are advertised on the voice session, and no
 * device class is declared in the call start: the wearable class drops
 * speech it takes as not addressed to it, which loses a call's opening
 * sentences.
 *
 * <p>Input frames are PCM16LE mono 24 kHz, at most 960 samples (40 ms)
 * each, sent as {@code input_audio_buffer.append} NDJSON events on a
 * duplex {@code POST /voice/realtime?call_id=...} stream. Reply audio
 * arrives as base64 PCM in {@code continuous_audio_video.delta} (or the
 * older {@code response.output_audio.delta}) events and is fenced by
 * {@link ReplyGate} after interruptions. Ending a call always posts
 * {@code /voice/end-call} on the same session, even on error, once the
 * call start was sent.
 *
 * <p>Half-duplex: microphone frames are dropped (never replayed) while
 * audible reply audio is queued or playing, plus a short settle. A live
 * source therefore keeps being drained while gated. Source EOF keeps a
 * paced quiet-microphone stream alive for provider endpointing until
 * the call ends, without a manual commit.
 */
public final class VoiceCall {
    public static final int SAMPLE_RATE = 24_000;
    public static final int FRAME_SAMPLES = 960;
    public static final int FRAME_BYTES = FRAME_SAMPLES * 2;
    static final int MAX_AUDIO_BYTES = SAMPLE_RATE * 2 * 4;
    static final int MAX_PLAYBACK_BYTES = SAMPLE_RATE * 2 * 5;
    static final long SETTLE_MS = 200;
    static final int AUDIBLE_RMS = 300;

    /** Live or file microphone input: one frame per call, null at EOF. */
    public interface AudioSource {
        /**
         * Returns the next PCM16LE mono 24 kHz frame (1..960 samples),
         * blocking until one is available, or null at end of input.
         */
        byte[] nextFrame();

        /** Releases the source and unblocks {@link #nextFrame()}. */
        default void close() {
        }
    }

    /** Reply audio output. {@link #write} may block to pace playback. */
    public interface AudioSink {
        /** Writes PCM16LE mono 24 kHz audio for playback. */
        void write(byte[] pcm);

        /** Discards queued-but-unplayed audio (barge-in, hangup). */
        void flush();

        /** Estimated bytes queued in the sink but not yet played. */
        int queuedBytes();

        /** Releases the sink. */
        default void close() {
        }
    }

    /** Call lifecycle and transcript news. Callbacks run on call threads. */
    public interface Listener {
        /** The server confirmed the call (hatch.voice.session). */
        default void onReady(String sessionId) {
        }

        /** A new reply response opened; transcript accumulation restarts. */
        default void onResponseStarted() {
        }

        /** Transcript words Muse is speaking (delta, or the whole text when done). */
        default void onTranscript(String text, boolean done) {
        }

        /** Whether Muse is working on a caller turn. */
        default void onWorking(boolean working) {
        }

        /** The server suppressed the current caller input. */
        default void onInputSuppressed() {
        }
    }

    /** The slice of a link session a voice call needs; Session implements it. */
    public interface VoiceTransport {
        StreamingRequest streamRequest(String method, String path, List<Header> headers,
                                       int maxBufferBytes, int maxBufferChunks);

        Map<String, Object> request(String method, String path, byte[] body,
                                    List<Header> headers, long timeoutMs);
    }

    /** Call tuning; defaults mirror the reference CLI. */
    public static final class Options {
        private boolean halfDuplex = true;
        private int micThreshold = 0;
        private long idleTimeoutMs = 45_000;
        private long overallTimeoutMs = 300_000;
        private long readyTimeoutMs = 35_000;
        private long cleanupTimeoutMs = 10_000;
        private String threadId;

        /** Mic gating while Muse speaks (default on; off needs headphones/AEC). */
        public Options halfDuplex(boolean halfDuplex) {
            this.halfDuplex = halfDuplex;
            return this;
        }

        /** RMS mic gate; frames below it are muted after a speech tail. 0 disables. */
        public Options micThreshold(int micThreshold) {
            if (micThreshold < 0 || micThreshold > 32767) {
                throw new MuseGadgetException("mic threshold must be between 0 and 32767");
            }
            this.micThreshold = micThreshold;
            return this;
        }

        /** Hang up after this much inactivity (no active turns). */
        public Options idleTimeoutMs(long idleTimeoutMs) {
            this.idleTimeoutMs = positive(idleTimeoutMs, "idle timeout");
            return this;
        }

        /** Maximum call length. */
        public Options overallTimeoutMs(long overallTimeoutMs) {
            this.overallTimeoutMs = positive(overallTimeoutMs, "overall timeout");
            return this;
        }

        /** How long call readiness may take after the start event. */
        public Options readyTimeoutMs(long readyTimeoutMs) {
            this.readyTimeoutMs = positive(readyTimeoutMs, "ready timeout");
            return this;
        }

        /** Target thread; null uses the primary thread. */
        public Options threadId(String threadId) {
            this.threadId = threadId;
            return this;
        }

        private static long positive(long value, String name) {
            if (value <= 0) {
                throw new MuseGadgetException(name + " must be positive");
            }
            return value;
        }
    }

    /** A queued input frame lost admission before encryption. */
    private static final class InputGated extends RuntimeException {
    }

    private record PlaybackFrame(byte[] pcm, boolean audible) {
    }

    private record HeldWords(String text, boolean done) {
    }

    private final VoiceTransport session;
    private final String deviceId;
    private final Options options;
    private final Listener listener;
    private final String callId = UUID.randomUUID().toString();
    private final Instant startedAt = Instant.now();
    private final ReplyGate gate = new ReplyGate();

    private final CountDownLatch readyLatch = new CountDownLatch(1);
    private volatile boolean ready;
    private volatile String sessionId;
    private volatile String threadId;
    private volatile boolean held;
    private volatile int micEpoch;
    private volatile boolean admissionSent;
    private volatile boolean remoteEnded;
    private volatile boolean stopRequested;
    private volatile String reason = "";
    private volatile boolean endCallAcknowledged;
    private volatile int advisoryErrorCount;

    private volatile StreamingRequest stream;
    private volatile AudioSource source;
    private volatile AudioSink sink;
    private final AtomicBoolean used = new AtomicBoolean();
    private volatile long startedMonoMs;
    private volatile long lastActivityMs;

    // Turn tracking: submission message id -> caller input item.
    private final Map<String, String> activeTurns = new HashMap<>();
    private volatile boolean working;

    // Playback queue, guarded by playbackLock.
    private final Object playbackLock = new Object();
    private final ArrayDeque<PlaybackFrame> playback = new ArrayDeque<>();
    private int playbackBytes;
    private int audibleQueuedFrames;
    private volatile long audiblePlayingUntilMs;

    // Held (unconfirmed) reply audio/words, guarded by heldLock.
    private final Object heldLock = new Object();
    private final List<byte[]> heldAudio = new ArrayList<>();
    private int heldAudioBytes;
    private final List<HeldWords> heldWords = new ArrayList<>();
    private boolean receivedAudio;

    public VoiceCall(Session session, String deviceId, Options options, Listener listener) {
        this((VoiceTransport) session, deviceId, options, listener);
    }

    public VoiceCall(VoiceTransport session, String deviceId, Options options, Listener listener) {
        this.session = session;
        this.deviceId = deviceId;
        this.options = options != null ? options : new Options();
        this.threadId = this.options.threadId;
        this.listener = listener != null ? listener : new Listener() {
        };
    }

    public String callId() {
        return callId;
    }

    public boolean isReady() {
        return ready;
    }

    /** Why the call ended, once it has ("" while running). */
    public String reason() {
        return reason;
    }

    public boolean endCallAcknowledged() {
        return endCallAcknowledged;
    }

    /**
     * Runs the call until remote stop/EOF, idle/overall deadline,
     * {@link #stop()}, or failure. Returns the termination reason.
     * Failures before readiness (including a refused admission) throw.
     */
    public String run(AudioSource source, AudioSink sink) {
        if (!used.compareAndSet(false, true)) {
            throw new MuseGadgetException("a VoiceCall can only run once");
        }
        if (stopRequested) {
            // Hung up before the call started: admit nothing.
            setReason("user_stop");
            return "user_stop";
        }
        this.source = source;
        this.sink = sink;
        startedMonoMs = System.currentTimeMillis();
        lastActivityMs = startedMonoMs;
        Thread input = daemon(this::inputLoop, "voice-call-input");
        Thread player = daemon(this::playbackLoop, "voice-call-playback");
        Thread watchdog = daemon(this::watchdogLoop, "voice-call-watchdog");
        RuntimeException error = null;
        try {
            startStream();
            input.start();
            player.start();
            watchdog.start();
            receiveLoop();
        } catch (RuntimeException e) {
            error = e;
        } finally {
            remoteEnded = true;
            micEpoch++;
            // Unblock the workers, then always end the call remotely if
            // the start may have been admitted.
            try {
                source.close();
            } catch (RuntimeException ignored) {
            }
            flushPlayback();
            RuntimeException cleanupError = null;
            try {
                cleanup();
            } catch (RuntimeException e) {
                cleanupError = e;
            }
            joinQuietly(input);
            joinQuietly(player);
            joinQuietly(watchdog);
            if (error == null && cleanupError != null && !endCallAcknowledged) {
                error = cleanupError;
            } else if (cleanupError != null) {
                log("voice cleanup failed: " + cleanupError.getMessage());
            }
        }
        if (error != null && !isExpectedClose(error)) {
            throw error;
        }
        return reason.isEmpty() ? "remote_end" : reason;
    }

    /** Hangs up: the run loop ends the call remotely and returns "user_stop". */
    public void stop() {
        setReason("user_stop");
        stopRequested = true;
        remoteEnded = true;
        micEpoch++;
        AudioSource s = source;
        if (s != null) {
            try {
                s.close();
            } catch (RuntimeException ignored) {
            }
        }
        StreamingRequest st = stream;
        if (st != null) {
            try {
                st.close();
            } catch (RuntimeException ignored) {
            }
        }
        readyLatch.countDown();
    }

    /**
     * Fences interrupted audio until a new caller turn and cancels the
     * open response best-effort (barge-in while Muse is speaking).
     */
    public void bargeIn() {
        String responseId = gate.openResponse;
        synchronized (gate) {
            gate.interrupt();
        }
        applyReplyFlush();
        if (responseId != null && !remoteEnded && stream != null) {
            try {
                sendEvent(new Obj().set("type", "response.cancel")
                        .set("response_id", responseId), false);
            } catch (RuntimeException e) {
                log("could not cancel interrupted response");
            }
        }
    }

    // ------------------------------------------------------------ start

    private void startStream() {
        stream = session.streamRequest("POST", "/voice/realtime?call_id=" + callId,
                List.of(new Header("Content-Type", "application/x-ndjson; charset=utf-8")),
                Streaming.MAX_BUFFER_BYTES, Streaming.MAX_BUFFER_CHUNKS);
        // Even an ambiguous send or a rejected readiness record may have
        // made admission side effects; cleanup uses our own call id.
        admissionSent = true;
        sendEvent(startEvent(), false);
        // This client ends the call on a session_control stop (drain,
        // then end-call), so Muse may end a call that way when the
        // caller says goodbye. A VM that doesn't know the key ignores
        // the offer.
        sendEvent(new Obj().set("type", "hatch.voice.capability.offer")
                .set("end_call_stop", 1L), false);
        stream.waitResponse(options.readyTimeoutMs);
    }

    /** The hatch.voice.call.start event. No device class is declared. */
    Obj startEvent() {
        Obj start = new Obj()
                .set("type", "hatch.voice.call.start")
                .set("call_id", callId)
                .set("device_id", deviceId)
                .set("call_media_type", "audio")
                .set("proactive_greeting_enabled", false);
        // No device class, timezone, or screen field: the official
        // client omits the wearable class (it drops speech judged not
        // addressed to it), sends screen:false only for screenless
        // callers, and never sends screen:true.
        if (threadId != null && !threadId.isEmpty()) {
            start.set("thread_id", threadId);
        }
        return start;
    }

    private void sendEvent(Obj event, boolean micInput) {
        byte[] data = (new String(WireJson.marshal(event), StandardCharsets.UTF_8) + "\n")
                .getBytes(StandardCharsets.UTF_8);
        int epoch = micEpoch;
        if (micInput) {
            stream.sendBody(data, false, () -> {
                if (gated() || epoch != micEpoch) {
                    throw new InputGated();
                }
            });
        } else {
            stream.sendBody(data, false);
        }
    }

    // ------------------------------------------------------------ receive

    private void receiveLoop() {
        NDJSONReader reader = new NDJSONReader(() -> stream.read(0), 0);
        Map<String, Object> event;
        while ((event = reader.next()) != null) {
            handleEvent(event);
            if ("remote_stop".equals(reason)) {
                return;
            }
        }
        if (!ready) {
            throw new MuseGadgetException("voice response ended before readiness");
        }
        drainPlayback();
        setReason("remote_end");
    }

    private void handleEvent(Map<String, Object> event) {
        Object kindValue = event.get("type");
        if (!(kindValue instanceof String kind)) {
            throw new MuseGadgetException("voice event has no type");
        }
        if (kind.equals("error")) {
            serverError(event);
            return;
        }
        boolean wasHolding;
        synchronized (gate) {
            wasHolding = gate.holding();
        }
        switch (kind) {
            case "hatch.voice.session" -> confirm(event);
            case "hatch.voice.switch_input_hold" -> {
                Boolean heldValue = WireJson.asBool(event.get("held"));
                if (heldValue == null) {
                    throw new MuseGadgetException("invalid input hold event");
                }
                if (held != heldValue) {
                    micEpoch++;
                }
                held = heldValue;
            }
            case "input_audio_buffer.speech_started" -> touchActivity();
            case "conversation.item.added" -> {
                if (isSessionControlStop(event)) {
                    if (!ready) {
                        throw new MuseGadgetException("stop received before voice readiness");
                    }
                    // The call_id here is a control id, not the admission
                    // call id. This dedicated response stream fences the
                    // call: drain, then cleanup ends it once.
                    drainPlayback();
                    setReason("remote_stop");
                    remoteEnded = true;
                    return;
                }
            }
            case "hatch.voice.turn_started", "hatch.voice.turn_settled" -> trackTurn(kind, event);
            case "response.created", "response.done", "response.completed" -> {
                touchActivity();
                if (kind.equals("response.created")) {
                    listener.onResponseStarted();
                }
            }
            case "response.output_audio_transcript.delta" -> {
                String delta = WireJson.asString(event.get("delta"));
                if (delta != null && !delta.isEmpty()) {
                    words(delta, false);
                }
            }
            case "response.output_audio_transcript.done" -> {
                String transcript = WireJson.asString(event.get("transcript"));
                if (transcript != null) {
                    words(transcript, true);
                }
            }
            default -> {
            }
        }
        String previousItem;
        synchronized (gate) {
            previousItem = gate.item;
            gate.event(event);
        }
        applyReplyFlush();
        boolean nowHolding;
        boolean confirmed;
        synchronized (gate) {
            nowHolding = gate.holding();
            confirmed = gate.confirmed;
        }
        if (wasHolding && !nowHolding) {
            if (confirmed) {
                releaseHeld();
            } else {
                clearHeld();
            }
        }
        if (kind.equals("hatch.voice.input_suppressed") && previousItem != null) {
            synchronized (gate) {
                if (gate.item == null) {
                    listener.onInputSuppressed();
                }
            }
        }
        byte[] pcm = audioFromEvent(event);
        if (pcm != null && pcm.length > 0) {
            handleAudio(event, pcm);
        }
    }

    private void handleAudio(Map<String, Object> event, byte[] pcm) {
        boolean anyNonZero = false;
        for (byte b : pcm) {
            if (b != 0) {
                anyNonZero = true;
                break;
            }
        }
        if (!anyNonZero && !receivedAudio) {
            // Validated zero keepalives may arrive before readiness.
            // Drop them without activating audio or renewing deadlines.
            if (ready) {
                synchronized (gate) {
                    gate.audio(event);
                }
                applyReplyFlush();
            }
            return;
        }
        if (!ready) {
            throw new MuseGadgetException("audio received before voice readiness");
        }
        int verdict;
        synchronized (gate) {
            verdict = gate.audio(event);
        }
        applyReplyFlush();
        if (verdict == ReplyGate.DROP) {
            return;
        }
        if (verdict == ReplyGate.HOLD) {
            synchronized (heldLock) {
                if (heldAudioBytes + pcm.length > MAX_PLAYBACK_BYTES) {
                    throw new MuseGadgetException("unconfirmed voice reply buffer full");
                }
                heldAudio.add(pcm);
                heldAudioBytes += pcm.length;
            }
            receivedAudio = true;
            return;
        }
        queuePcm(pcm);
    }

    private void words(String text, boolean done) {
        int verdict;
        synchronized (gate) {
            verdict = gate.words();
        }
        if (verdict == ReplyGate.PLAY) {
            listener.onTranscript(text, done);
        } else if (verdict == ReplyGate.HOLD) {
            synchronized (heldLock) {
                heldWords.add(new HeldWords(text, done));
            }
        }
    }

    private void releaseHeld() {
        List<byte[]> audio;
        List<HeldWords> words;
        synchronized (heldLock) {
            audio = new ArrayList<>(heldAudio);
            words = new ArrayList<>(heldWords);
            heldAudio.clear();
            heldWords.clear();
            heldAudioBytes = 0;
        }
        for (byte[] pcm : audio) {
            queuePcm(pcm);
        }
        for (HeldWords held : words) {
            listener.onTranscript(held.text(), held.done());
        }
    }

    private void clearHeld() {
        synchronized (heldLock) {
            heldAudio.clear();
            heldWords.clear();
            heldAudioBytes = 0;
        }
    }

    private void confirm(Map<String, Object> event) {
        if (ready || !callId.equals(event.get("call_id"))) {
            throw new MuseGadgetException("duplicate or mismatched voice call identity");
        }
        String sid = WireJson.asString(event.get("session_id"));
        String tid = WireJson.asString(event.get("thread_id"));
        if (sid == null || sid.isBlank()) {
            throw new MuseGadgetException("voice readiness is missing session identity");
        }
        if (threadId != null && !threadId.isEmpty() && !threadId.equals(tid)) {
            throw new MuseGadgetException("voice thread identity mismatch");
        }
        if (event.get("thread_id") != null && (tid == null || tid.isBlank())) {
            throw new MuseGadgetException("invalid voice thread identity");
        }
        sessionId = sid;
        threadId = tid;
        ready = true;
        touchActivity();
        readyLatch.countDown();
        log("voice call ready");
        listener.onReady(sid);
    }

    private void serverError(Map<String, Object> event) {
        Map<String, Object> error = WireJson.asMap(event.get("error"));
        if (error == null) {
            throw new MuseGadgetException("invalid voice error event");
        }
        if (!ready || "session_dead".equals(error.get("code"))) {
            throw new MuseGadgetException("voice session failed");
        }
        // Operation/turn errors do not mean this media session ended.
        // Never log the server message: it may contain user data.
        advisoryErrorCount++;
        if (advisoryErrorCount == 1) {
            log("voice operation reported an error; session remains open");
        }
    }

    private boolean isSessionControlStop(Map<String, Object> event) {
        Map<String, Object> item = WireJson.asMap(event.get("item"));
        if (item == null || !"session_control".equals(item.get("type"))) {
            return false;
        }
        String controlId = WireJson.asString(item.get("call_id"));
        String name = WireJson.asString(item.get("name"));
        return controlId != null && !controlId.isEmpty() && controlId.length() <= 128
                && name != null && name.trim().equalsIgnoreCase("stop");
    }

    private void trackTurn(String kind, Map<String, Object> event) {
        synchronized (activeTurns) {
            if (kind.equals("hatch.voice.turn_started")) {
                String messageId = ReplyGate.identifier(event.get("submission_message_id"));
                String itemId = ReplyGate.identifier(event.get("item_id"));
                if (messageId == null || itemId == null) {
                    throw new MuseGadgetException("invalid voice turn identity");
                }
                if (!activeTurns.containsKey(messageId)) {
                    if (activeTurns.size() >= 64) {
                        throw new MuseGadgetException("too many active voice turns");
                    }
                    activeTurns.put(messageId, itemId);
                }
            } else {
                String messageId = ReplyGate.identifier(event.get("response_message_id"));
                if (messageId != null) {
                    String itemId = activeTurns.get(messageId);
                    if (itemId != null) {
                        // A delayed response aliases the original input
                        // item; settle that item, never a later caller's.
                        activeTurns.values().removeIf(itemId::equals);
                    }
                }
            }
            touchActivity();
            boolean nowWorking = !activeTurns.isEmpty();
            if (nowWorking != working) {
                working = nowWorking;
                listener.onWorking(nowWorking);
            }
        }
    }

    // ------------------------------------------------------------ audio in

    private boolean gated() {
        if (remoteEnded || held) {
            return true;
        }
        if (!options.halfDuplex) {
            return false;
        }
        synchronized (playbackLock) {
            if (audibleQueuedFrames > 0) {
                return true;
            }
        }
        return System.currentTimeMillis() < audiblePlayingUntilMs;
    }

    private void inputLoop() {
        try {
            readyLatch.await(options.readyTimeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }
        if (!ready) {
            return;
        }
        long lastSpeechMs = 0;
        long nextSendMs = System.currentTimeMillis();
        boolean eof = false;
        while (!stopRequested && !remoteEnded) {
            byte[] pcm;
            if (eof) {
                // Automatic endpointing needs a continuing quiet
                // microphone; generate one bounded frame at a time.
                pcm = new byte[FRAME_BYTES];
            } else {
                pcm = source.nextFrame();
                if (pcm == null) {
                    if (stopRequested || remoteEnded) {
                        return;
                    }
                    eof = true;
                    continue;
                }
            }
            if (pcm.length == 0 || pcm.length > FRAME_BYTES || pcm.length % 2 != 0) {
                log("voice input frame invalid: " + pcm.length + " bytes");
                return;
            }
            if (!eof && gated()) {
                continue; // Live capture is dropped while gated, never replayed.
            }
            int epoch = micEpoch;
            long now = System.currentTimeMillis();
            double rms = pcmRms(pcm);
            if (rms >= Math.max(AUDIBLE_RMS, options.micThreshold)) {
                touchActivity();
                lastSpeechMs = now;
            }
            boolean muted = eof
                    || (rms < options.micThreshold && now - lastSpeechMs > 400);
            byte[] toSend = muted ? new byte[pcm.length] : pcm;
            // Pace sends to real time; live capture already arrives in
            // real time, so this only bounds a fast source.
            long waitMs = nextSendMs - System.currentTimeMillis();
            if (waitMs > 0) {
                sleep(waitMs);
            }
            if (epoch != micEpoch || gated()) {
                continue;
            }
            try {
                sendEvent(new Obj()
                        .set("type", "input_audio_buffer.append")
                        .set("audio", Base64.getEncoder().encodeToString(toSend))
                        .set("send_timestamp_ms", System.currentTimeMillis()), true);
            } catch (InputGated gatedFrame) {
                continue;
            } catch (RuntimeException e) {
                if (!stopRequested && !remoteEnded) {
                    log("voice input send failed: " + e.getMessage());
                    setReason("input_failed");
                    stopStreamQuietly();
                }
                return;
            }
            long durationMs = pcm.length * 1000L / (SAMPLE_RATE * 2);
            nextSendMs = Math.max(nextSendMs + durationMs,
                    System.currentTimeMillis() - durationMs);
        }
    }

    // ------------------------------------------------------------ audio out

    private void queuePcm(byte[] pcm) {
        receivedAudio = true;
        synchronized (playbackLock) {
            if (playbackBytes + pcm.length > MAX_PLAYBACK_BYTES) {
                throw new MuseGadgetException("voice playback buffer full");
            }
            for (int offset = 0; offset < pcm.length; offset += FRAME_BYTES) {
                int len = Math.min(FRAME_BYTES, pcm.length - offset);
                byte[] part = new byte[len];
                System.arraycopy(pcm, offset, part, 0, len);
                boolean audible = pcmRms(part) >= AUDIBLE_RMS;
                playback.addLast(new PlaybackFrame(part, audible));
                if (audible) {
                    audibleQueuedFrames++;
                    if (options.halfDuplex) {
                        micEpoch++;
                    }
                    touchActivity();
                }
            }
            playbackBytes += pcm.length;
            playbackLock.notifyAll();
        }
    }

    private void playbackLoop() {
        while (true) {
            PlaybackFrame frame;
            synchronized (playbackLock) {
                while (playback.isEmpty()) {
                    if (remoteEnded) {
                        return;
                    }
                    try {
                        playbackLock.wait(100);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
                frame = playback.pollFirst();
                playbackBytes -= frame.pcm().length;
                if (frame.audible()) {
                    audibleQueuedFrames--;
                }
            }
            try {
                sink.write(frame.pcm());
            } catch (RuntimeException e) {
                if (!remoteEnded) {
                    log("voice playback failed: " + e.getMessage());
                }
                return;
            }
            if (frame.audible()) {
                long queuedMs = Math.max(0, sink.queuedBytes()) * 1000L / (SAMPLE_RATE * 2);
                audiblePlayingUntilMs = System.currentTimeMillis() + queuedMs + SETTLE_MS;
                touchActivity();
            }
        }
    }

    private void applyReplyFlush() {
        boolean[] flags;
        synchronized (gate) {
            flags = gate.takeFlush();
        }
        if (flags[0]) {
            flushPlayback();
        } else if (flags[1]) {
            clearHeld();
        }
    }

    private void flushPlayback() {
        synchronized (playbackLock) {
            playback.clear();
            playbackBytes = 0;
            audibleQueuedFrames = 0;
            playbackLock.notifyAll();
        }
        audiblePlayingUntilMs = 0;
        clearHeld();
        AudioSink s = sink;
        if (s != null) {
            try {
                s.flush();
            } catch (RuntimeException ignored) {
            }
        }
    }

    private void drainPlayback() {
        remoteEnded = true;
        long deadline = System.currentTimeMillis()
                + MAX_PLAYBACK_BYTES * 1000L / (SAMPLE_RATE * 2) + SETTLE_MS;
        while (System.currentTimeMillis() < deadline) {
            boolean queued;
            synchronized (playbackLock) {
                queued = !playback.isEmpty();
            }
            int sinkQueued = 0;
            try {
                sinkQueued = sink != null ? sink.queuedBytes() : 0;
            } catch (RuntimeException e) {
                return;
            }
            if (!queued && sinkQueued <= 0
                    && System.currentTimeMillis() >= audiblePlayingUntilMs - SETTLE_MS) {
                return;
            }
            sleep(40);
        }
    }

    // ------------------------------------------------------------ watchdog/cleanup

    private void watchdogLoop() {
        long readyDeadline = startedMonoMs
                + Math.min(options.readyTimeoutMs, options.overallTimeoutMs);
        while (!remoteEnded && !stopRequested) {
            long now = System.currentTimeMillis();
            if (now - startedMonoMs >= options.overallTimeoutMs) {
                setReason("overall_timeout");
                stopStreamQuietly();
                return;
            }
            if (!ready && now >= readyDeadline) {
                setReason("ready_timeout");
                stopStreamQuietly();
                return;
            }
            boolean turnsActive;
            synchronized (activeTurns) {
                turnsActive = !activeTurns.isEmpty();
            }
            if (ready && !turnsActive && now - lastActivityMs >= options.idleTimeoutMs) {
                setReason("idle_timeout");
                stopStreamQuietly();
                return;
            }
            sleep(100);
        }
    }

    private void cleanup() {
        RuntimeException error = null;
        try {
            if (admissionSent) {
                Instant ended = Instant.now();
                if (!ended.isAfter(startedAt)) {
                    ended = startedAt.plusMillis(1);
                }
                Obj body = new Obj()
                        .set("call_id", callId)
                        .set("call_started_at", isoMillis(startedAt))
                        .set("call_ended_at", isoMillis(ended));
                if (threadId != null && !threadId.isEmpty()) {
                    body.set("thread_id", threadId);
                }
                Map<String, Object> result = session.request("POST", "/voice/end-call",
                        WireJson.marshal(body),
                        List.of(new Header("Content-Type", "application/json")),
                        options.cleanupTimeoutMs);
                Map<String, Object> response = WireJson.asMap(result.get("response"));
                Map<String, Object> inner = response != null
                        ? WireJson.asMap(response.get("result")) : null;
                if (!Boolean.TRUE.equals(result.get("ok")) || response == null
                        || !Boolean.TRUE.equals(response.get("ok")) || inner == null
                        || !Boolean.TRUE.equals(inner.get("ok"))) {
                    throw new MuseGadgetException("voice end-call was not acknowledged");
                }
                endCallAcknowledged = true;
            }
            if (stream != null) {
                try {
                    stream.halfClose();
                } catch (RuntimeException ignored) {
                }
            }
        } catch (RuntimeException e) {
            error = e;
        } finally {
            if (stream != null) {
                try {
                    stream.close();
                } catch (RuntimeException ignored) {
                }
            }
        }
        if (error != null) {
            throw error;
        }
    }

    private void stopStreamQuietly() {
        remoteEnded = true;
        micEpoch++;
        StreamingRequest st = stream;
        if (st != null) {
            try {
                st.close();
            } catch (RuntimeException ignored) {
            }
        }
        readyLatch.countDown();
    }

    private boolean isExpectedClose(RuntimeException e) {
        if (reason.isEmpty() || "remote_end".equals(reason) || "remote_stop".equals(reason)) {
            return false;
        }
        String message = String.valueOf(e.getMessage());
        return message.contains("closed") || message.contains("reset")
                || message.contains("session ended");
    }

    // ------------------------------------------------------------ helpers

    /** Decodes reply PCM from an audio delta event, or null. */
    static byte[] audioFromEvent(Map<String, Object> event) {
        Object kind = event.get("type");
        String encoded;
        if ("continuous_audio_video.delta".equals(kind)) {
            Map<String, Object> audio = WireJson.asMap(event.get("audio_delta"));
            if (audio == null) {
                if (event.get("audio_delta") == null) {
                    return null;
                }
                throw new MuseGadgetException("invalid audio delta");
            }
            Object formatValue = audio.get("format");
            if (formatValue != null) {
                Map<String, Object> format = WireJson.asMap(formatValue);
                String type = format != null ? WireJson.asString(format.get("type")) : null;
                Long rate = format != null ? WireJson.asInt64(format.get("rate")) : null;
                if (format == null || (type != null && !type.isEmpty() && !"audio/pcm".equals(type))
                        || rate == null || rate != SAMPLE_RATE) {
                    throw new MuseGadgetException(
                            "unsupported audio format; expected PCM16LE mono 24 kHz");
                }
            }
            Long channels = WireJson.asInt64(audio.get("num_channels"));
            if (channels != null && channels != 1) {
                throw new MuseGadgetException("voice audio must be mono");
            }
            encoded = WireJson.asString(audio.get("audio_frames"));
        } else if ("response.output_audio.delta".equals(kind)
                || "response.audio.delta".equals(kind)) {
            encoded = WireJson.asString(event.get("delta"));
        } else {
            return null;
        }
        if (encoded == null || encoded.length() > ((MAX_AUDIO_BYTES + 2) / 3) * 4) {
            throw new MuseGadgetException("invalid or oversized audio delta");
        }
        byte[] pcm;
        try {
            pcm = Base64.getDecoder().decode(encoded);
        } catch (IllegalArgumentException e) {
            throw new MuseGadgetException("invalid audio base64");
        }
        if (pcm.length % 2 != 0 || pcm.length > MAX_AUDIO_BYTES) {
            throw new MuseGadgetException("invalid PCM16 audio length");
        }
        return pcm;
    }

    static double pcmRms(byte[] pcm) {
        if (pcm.length < 2) {
            return 0;
        }
        double sum = 0;
        int samples = pcm.length / 2;
        for (int i = 0; i < samples; i++) {
            int sample = (short) ((pcm[2 * i] & 0xFF) | (pcm[2 * i + 1] << 8));
            sum += (double) sample * sample;
        }
        return Math.sqrt(sum / samples);
    }

    private static final DateTimeFormatter ISO_MILLIS =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'")
                    .withZone(ZoneOffset.UTC);

    static String isoMillis(Instant instant) {
        return ISO_MILLIS.format(instant);
    }

    private void setReason(String newReason) {
        synchronized (this) {
            if (reason.isEmpty()) {
                reason = newReason;
            }
        }
    }

    private void touchActivity() {
        lastActivityMs = System.currentTimeMillis();
    }

    private static Thread daemon(Runnable r, String name) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        return t;
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void joinQuietly(Thread t) {
        if (t == null) {
            return;
        }
        try {
            t.join(1_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void log(String message) {
        System.err.println("musegadget: " + message);
    }
}
