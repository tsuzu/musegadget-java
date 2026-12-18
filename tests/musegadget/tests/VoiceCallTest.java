package musegadget.tests;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;

import musegadget.noise.ApplicationResponse;
import musegadget.noise.DecryptedFrame;
import musegadget.noise.Header;
import musegadget.noise.Transport;
import musegadget.streaming.StreamingRequest;
import musegadget.streaming.StreamingSession;
import musegadget.voicecall.ReplyGate;
import musegadget.voicecall.VoiceCall;

/** ReplyGate fencing plus a fake-transport VoiceCall end to end. */
public final class VoiceCallTest {
    private VoiceCallTest() {
    }

    public static void runAll() {
        gatePlaysUnfencedAndFencesInterrupted();
        gateHoldsUntilMatchingTurn();
        gateDropsOnMismatchedTurn();
        identifiersValidated();
        fakeCallPlaysAudioAndEndsCleanly();
        refusedAdmissionStillEndsCall();
        unsupportedAudioFormatFailsButEndsCall();
        stopBeforeRunAdmitsNothing();
    }

    private static Map<String, Object> event(String type, Object... kv) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("type", type);
        for (int i = 0; i < kv.length; i += 2) {
            event.put((String) kv[i], kv[i + 1]);
        }
        return event;
    }

    private static Map<String, Object> audioEvent(String providerId) {
        return event("continuous_audio_video.delta", "response_id", providerId);
    }

    private static void gatePlaysUnfencedAndFencesInterrupted() {
        ReplyGate gate = new ReplyGate();
        Check.eq(ReplyGate.PLAY, gate.audio(audioEvent("p1")), "unfenced audio plays");
        gate.event(event("input_audio_buffer.speech_started", "item_id", "i1"));
        Check.eq(ReplyGate.DROP, gate.audio(audioEvent("p1")),
                "interrupted provider audio is fenced");
        Check.eq(ReplyGate.DROP, gate.words(), "interrupted words are fenced");
    }

    private static void gateHoldsUntilMatchingTurn() {
        ReplyGate gate = new ReplyGate();
        gate.audio(audioEvent("p1"));
        gate.event(event("input_audio_buffer.speech_started", "item_id", "i1"));
        Check.eq(ReplyGate.HOLD, gate.audio(audioEvent("p2")),
                "new reply held until its caller turn confirms");
        Check.isTrue(gate.holding(), "gate reports holding");
        gate.event(event("hatch.voice.turn_started",
                "submission_message_id", "m1", "item_id", "i1"));
        Check.isFalse(gate.holding(), "matching turn releases the hold");
        Check.eq(ReplyGate.PLAY, gate.audio(audioEvent("p2")),
                "confirmed provider audio plays");
    }

    private static void gateDropsOnMismatchedTurn() {
        ReplyGate gate = new ReplyGate();
        gate.event(event("input_audio_buffer.speech_started", "item_id", "i1"));
        Check.eq(ReplyGate.HOLD, gate.audio(audioEvent("p2")), "reply held");
        gate.event(event("hatch.voice.turn_started",
                "submission_message_id", "m2", "item_id", "i2"));
        Check.eq(ReplyGate.DROP, gate.audio(audioEvent("p2")),
                "mismatched turn drops the held reply");
        Check.eq(ReplyGate.DROP, gate.audio(audioEvent("p3")),
                "later audio stays dropped while blocked");
    }

    private static void identifiersValidated() {
        Check.eq("abc", ReplyGate.identifier("abc"), "plain identifier");
        Check.isNull(ReplyGate.identifier(""), "empty identifier rejected");
        Check.isNull(ReplyGate.identifier(42L), "non-string identifier rejected");
        Check.isNull(ReplyGate.identifier("a\0b"), "NUL identifier rejected");
        Check.eq("p1", ReplyGate.providerId(audioEvent("p1")), "provider id read");
        Check.isNull(ReplyGate.providerId(event("response.created", "response_id", "p1")),
                "provider id only from CAVD deltas");
    }

    // ------------------------------------------------------------ fakes

    private static final class FakeStreamingSession implements StreamingSession {
        @Override
        public Transport transport() {
            return null;
        }

        @Override
        public void sendEncrypted(Callable<List<byte[]>> encrypt, Check check) {
            // Never call encrypt: it would dereference the null transport.
            // The check still runs, as on a real session's send lock.
            if (check != null) {
                check.run();
            }
        }

        @Override
        public void unregisterRequest(long streamId) {
        }
    }

    private static final class FakeTransport implements VoiceCall.VoiceTransport {
        int status = 200;
        String responseBody = "";
        String streamMethod;
        String streamPath;
        List<Header> streamHeaders;
        String endCallPath;
        String endCallBody;

        @Override
        public StreamingRequest streamRequest(String method, String path,
                List<Header> headers, int maxBufferBytes, int maxBufferChunks) {
            streamMethod = method;
            streamPath = path;
            streamHeaders = headers;
            StreamingRequest stream = new StreamingRequest(
                    new FakeStreamingSession(), 7, maxBufferBytes, maxBufferChunks);
            DecryptedFrame frame = new DecryptedFrame();
            frame.kind = "response";
            frame.streamId = 7;
            ApplicationResponse response = new ApplicationResponse();
            response.status = status;
            response.body = responseBody.getBytes(StandardCharsets.UTF_8);
            response.endBody = true;
            frame.response = response;
            stream.onFrame(frame);
            return stream;
        }

        @Override
        public Map<String, Object> request(String method, String path, byte[] body,
                List<Header> headers, long timeoutMs) {
            endCallPath = path;
            endCallBody = new String(body, StandardCharsets.UTF_8);
            Map<String, Object> inner = new LinkedHashMap<>();
            inner.put("ok", true);
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("ok", true);
            response.put("result", inner);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("ok", true);
            result.put("status", 200L);
            result.put("response", response);
            return result;
        }
    }

    private static final class CollectingSink implements VoiceCall.AudioSink {
        final List<byte[]> writes = new ArrayList<>();
        int flushes;

        @Override
        public void write(byte[] pcm) {
            writes.add(pcm.clone());
        }

        @Override
        public void flush() {
            flushes++;
        }

        @Override
        public int queuedBytes() {
            return 0;
        }

        byte[] all() {
            int total = 0;
            for (byte[] w : writes) {
                total += w.length;
            }
            byte[] out = new byte[total];
            int offset = 0;
            for (byte[] w : writes) {
                System.arraycopy(w, 0, out, offset, w.length);
                offset += w.length;
            }
            return out;
        }
    }

    private static byte[] loudPcm(int samples) {
        byte[] pcm = new byte[samples * 2];
        for (int i = 0; i < samples; i++) {
            int sample = 8000;
            pcm[2 * i] = (byte) (sample & 0xFF);
            pcm[2 * i + 1] = (byte) (sample >> 8);
        }
        return pcm;
    }

    private static void fakeCallPlaysAudioAndEndsCleanly() {
        FakeTransport transport = new FakeTransport();
        List<String> transcript = new ArrayList<>();
        boolean[] ready = {false};
        VoiceCall call = new VoiceCall(transport, "homelink-test",
                new VoiceCall.Options().idleTimeoutMs(5_000).overallTimeoutMs(10_000),
                new VoiceCall.Listener() {
                    @Override
                    public void onReady(String sessionId) {
                        ready[0] = true;
                        Check.eq("s1", sessionId, "ready session id");
                    }

                    @Override
                    public void onTranscript(String text, boolean done) {
                        transcript.add(text);
                    }
                });
        byte[] pcm = loudPcm(480);
        String encoded = Base64.getEncoder().encodeToString(pcm);
        transport.responseBody =
                "{\"type\":\"hatch.voice.session\",\"call_id\":\"" + call.callId()
                        + "\",\"session_id\":\"s1\"}\n"
                        + "{\"type\":\"response.created\",\"response\":{\"id\":\"r1\"}}\n"
                        + "{\"type\":\"continuous_audio_video.delta\",\"response_id\":\"p1\","
                        + "\"audio_delta\":{\"format\":{\"type\":\"audio/pcm\",\"rate\":24000},"
                        + "\"num_channels\":1,\"audio_frames\":\"" + encoded + "\"}}\n"
                        + "{\"type\":\"response.output_audio_transcript.delta\","
                        + "\"delta\":\"hello\"}\n";
        CollectingSink sink = new CollectingSink();
        String reason = call.run(() -> null, sink);
        Check.eq("remote_end", reason, "call ends on remote EOF");
        Check.isTrue(ready[0], "listener saw readiness");
        Check.isTrue(call.isReady(), "call ready");
        Check.isTrue(call.endCallAcknowledged(), "end-call acknowledged");
        Check.eqBytes(pcm, sink.all(), "reply PCM reaches the sink unchanged");
        Check.eq(List.of("hello"), transcript, "transcript delivered");
        Check.eq("POST", transport.streamMethod, "realtime stream method");
        Check.isTrue(transport.streamPath.startsWith("/voice/realtime?call_id="),
                "realtime stream path");
        Check.eq("/voice/end-call", transport.endCallPath, "end-call path");
        Check.isTrue(transport.endCallBody.contains(call.callId()),
                "end-call carries the call id");
        Check.isTrue(transport.endCallBody.contains("call_started_at"),
                "end-call carries start time");
    }

    private static void refusedAdmissionStillEndsCall() {
        FakeTransport transport = new FakeTransport();
        transport.status = 403;
        transport.responseBody = "forbidden";
        VoiceCall call = new VoiceCall(transport, "homelink-test",
                new VoiceCall.Options().readyTimeoutMs(5_000), null);
        RuntimeException thrown = null;
        try {
            call.run(() -> null, new CollectingSink());
        } catch (RuntimeException e) {
            thrown = e;
        }
        Check.notNull(thrown, "refused admission throws");
        Check.isFalse(call.isReady(), "refused call never ready");
        Check.eq("/voice/end-call", transport.endCallPath,
                "end-call attempted even when admission was refused");
        Check.isTrue(call.endCallAcknowledged(), "cleanup end-call acknowledged");
    }

    private static void stopBeforeRunAdmitsNothing() {
        FakeTransport transport = new FakeTransport();
        VoiceCall call = new VoiceCall(transport, "homelink-test", null, null);
        call.stop();
        String reason = call.run(() -> null, new CollectingSink());
        Check.eq("user_stop", reason, "stop before run returns user_stop");
        Check.isNull(transport.streamPath, "no realtime stream opened");
        Check.isNull(transport.endCallPath, "no end-call for a call never admitted");
    }

    private static void unsupportedAudioFormatFailsButEndsCall() {
        FakeTransport transport = new FakeTransport();
        VoiceCall call = new VoiceCall(transport, "homelink-test",
                new VoiceCall.Options().idleTimeoutMs(5_000).overallTimeoutMs(10_000), null);
        String encoded = Base64.getEncoder().encodeToString(loudPcm(16));
        transport.responseBody =
                "{\"type\":\"hatch.voice.session\",\"call_id\":\"" + call.callId()
                        + "\",\"session_id\":\"s1\"}\n"
                        + "{\"type\":\"continuous_audio_video.delta\",\"response_id\":\"p1\","
                        + "\"audio_delta\":{\"format\":{\"type\":\"audio/pcm\",\"rate\":16000},"
                        + "\"num_channels\":1,\"audio_frames\":\"" + encoded + "\"}}\n";
        RuntimeException thrown = null;
        try {
            call.run(() -> null, new CollectingSink());
        } catch (RuntimeException e) {
            thrown = e;
        }
        Check.notNull(thrown, "unsupported sample rate throws");
        Check.isTrue(String.valueOf(thrown.getMessage()).contains("24 kHz"),
                "error names the expected format");
        Check.eq("/voice/end-call", transport.endCallPath,
                "end-call attempted after a mid-call failure");
    }
}
