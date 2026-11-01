package musegadget.noise;

import java.util.ArrayList;
import java.util.List;

/**
 * The Noise transport, mirroring the Go transport.go: after the XX
 * handshake, HTTP-like requests and responses are framed as ServiceFrames,
 * wrapped in ServiceRequest/ServiceResponse envelopes, chunked into
 * NoiseTransportFrames and encrypted with the split cipher states. Any
 * failure marks the transport dead; the cipher state is never reused.
 *
 * <p>A null service means the daemon service, matching Go's nil handling in
 * CoerceService; use {@link ServiceType#coerce(Object)} to resolve a service
 * given by name or number first.
 */
public final class Transport {
    private static final byte[] EMPTY_AD = new byte[0];

    private final CipherState send;
    private final CipherState recv;
    private final NoiseFrameDecoder decoder = new NoiseFrameDecoder();
    private long nextStreamID = 1;
    private boolean dead;

    /** Creates a transport from the handshake's split states (send first, receive second). */
    public Transport(CipherState send, CipherState recv) {
        this.send = send;
        this.recv = recv;
    }

    /** Reports whether the transport has failed (Go: Dead). */
    public boolean dead() {
        return dead;
    }

    private void assertAlive() {
        if (dead) {
            throw new ProtocolError("NoiseTransport: dead after prior failure");
        }
    }

    // ---- sending ----

    /** Sends a complete request (body included, end_body). */
    public EncryptedFrames encryptHTTPRequest(String method, String path, byte[] body,
                                              ServiceType service, List<Header> headers) {
        return sendApplicationRequest(method, path, body, service, headers, true);
    }

    /** Sends a complete request to the daemon service with no headers. */
    public EncryptedFrames encryptHTTPRequest(String method, String path, byte[] body) {
        return sendApplicationRequest(method, path, body, ServiceType.DAEMON, null, true);
    }

    /** Sends a request head with no body yet (end_body false). */
    public EncryptedFrames startStreamRequest(String method, String path,
                                              ServiceType service, List<Header> headers) {
        return sendApplicationRequest(method, path, null, service, headers, false);
    }

    /** Sends a request head to the daemon service with no headers. */
    public EncryptedFrames startStreamRequest(String method, String path) {
        return sendApplicationRequest(method, path, null, ServiceType.DAEMON, null, false);
    }

    private EncryptedFrames sendApplicationRequest(String method, String path, byte[] body,
                                                   ServiceType service, List<Header> headers,
                                                   boolean endBody) {
        try {
            assertAlive();
            ServiceType svc = service == null ? ServiceType.DAEMON : service;
            long streamID = nextStreamID++;
            ServiceFrame frame = ServiceFrame.request(streamID,
                    new ApplicationRequest(method, path, headers, body, endBody));
            List<byte[]> frames = encryptRequest(svc, frame);
            return new EncryptedFrames(streamID, frames);
        } catch (RuntimeException e) {
            dead = true;
            throw e;
        }
    }

    /** Encrypts one body chunk for an open stream. */
    public List<byte[]> encryptBodyChunk(long streamID, byte[] data, ServiceType service, boolean endBody) {
        try {
            assertAlive();
            ServiceType svc = service == null ? ServiceType.DAEMON : service;
            return encryptRequest(svc, ServiceFrame.bodyChunk(streamID, new BodyChunk(data, endBody)));
        } catch (RuntimeException e) {
            dead = true;
            throw e;
        }
    }

    /**
     * Encrypts a stream reset with the default (daemon service, CANCELLED
     * code), as the link client uses it.
     */
    public List<byte[]> encryptReset(long streamID, String reason) {
        return encryptResetFull(streamID, ServiceType.DAEMON, reason, ResetCode.CANCELLED);
    }

    /** Encrypts a stream reset with an explicit service/code. */
    public List<byte[]> encryptResetFull(long streamID, ServiceType service, String reason, ResetCode code) {
        try {
            assertAlive();
            ServiceType svc = service == null ? ServiceType.DAEMON : service;
            return encryptRequest(svc, ServiceFrame.reset(streamID, new Reset(code, reason)));
        } catch (RuntimeException e) {
            dead = true;
            throw e;
        }
    }

    // ---- receiving ----

    /**
     * Decrypts and decodes one inbound WebSocket message. Returns null while
     * a chunked envelope is incomplete.
     */
    public DecryptedFrame decryptFrame(byte[] ciphertext) {
        try {
            assertAlive();
            return doDecryptFrame(ciphertext);
        } catch (RuntimeException e) {
            dead = true;
            throw e;
        }
    }

    private DecryptedFrame doDecryptFrame(byte[] ciphertext) {
        byte[] plainFrame = recv.decryptWithAD(EMPTY_AD, ciphertext);
        byte[] reassembled = decoder.decode(plainFrame);
        if (reassembled == null) {
            return null;
        }
        ServiceResponse response = Envelope.decodeServiceResponse(reassembled);
        if (response.payload == null || response.payload.length == 0) {
            throw new ProtocolError("empty ServiceResponse payload");
        }
        ServiceFrame frame = Envelope.decodeServiceFrame(response.payload);
        String kind = frame.kind == null ? "" : frame.kind;
        switch (kind) {
            case ServiceFrame.KIND_RESPONSE -> {
                if (frame.response == null) {
                    throw new ProtocolError("invalid response frame");
                }
                return new DecryptedFrame(ServiceFrame.KIND_RESPONSE, frame.streamId,
                        frame.response, null, null);
            }
            case ServiceFrame.KIND_BODY_CHUNK -> {
                if (frame.bodyChunk == null) {
                    throw new ProtocolError("invalid body_chunk frame");
                }
                return new DecryptedFrame(ServiceFrame.KIND_BODY_CHUNK, frame.streamId,
                        null, frame.bodyChunk, null);
            }
            case ServiceFrame.KIND_RESET -> {
                if (frame.reset == null) {
                    throw new ProtocolError("invalid reset frame");
                }
                return new DecryptedFrame(ServiceFrame.KIND_RESET, frame.streamId,
                        null, null, frame.reset);
            }
            case ServiceFrame.KIND_REQUEST -> throw new ProtocolError(
                    "NoiseTransport: unexpected request frame from server");
            default -> {
                return null;
            }
        }
    }

    private List<byte[]> encryptRequest(ServiceType service, ServiceFrame frame) {
        byte[] frameBytes = Envelope.encodeServiceFrame(frame);
        byte[] requestBytes = Envelope.encodeServiceRequest(new ServiceRequest(service, frameBytes));
        List<byte[]> protoFrames = Framing.encodeNoiseFrames(requestBytes, null);
        List<byte[]> encrypted = new ArrayList<>(protoFrames.size());
        for (byte[] plain : protoFrames) {
            encrypted.add(send.encryptWithAD(EMPTY_AD, plain));
        }
        return encrypted;
    }

    // ---- envelope helpers (receiving side / servers / tests) ----

    /**
     * Decodes a ServiceRequest envelope into its frame (the receiving side's
     * counterpart).
     */
    public static ServiceFrame decodeRequestEnvelope(byte[] data) {
        ServiceRequest request = Envelope.decodeServiceRequest(data);
        return Envelope.decodeServiceFrame(request.payload);
    }

    /** Encodes a frame as a ServiceResponse envelope. */
    public static byte[] encodeResponseEnvelope(ServiceFrame frame) {
        byte[] frameBytes = Envelope.encodeServiceFrame(frame);
        return Envelope.encodeServiceResponse(new ServiceResponse(frameBytes));
    }
}
