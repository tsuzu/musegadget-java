package musegadget.noise;

/**
 * The service envelope carried inside Noise transport frames, mirroring the
 * Go envelope.go: ServiceRequest/ServiceResponse wrap a ServiceFrame, which
 * multiplexes HTTP-like requests and responses over numbered streams.
 * Zero-valued and empty fields are omitted on the wire, exactly as in Go.
 */
public final class Envelope {
    private Envelope() {
    }

    // ---- Header ----

    public static byte[] encodeHeader(Header h) {
        Proto.Writer w = new Proto.Writer();
        if (h.key != null && !h.key.isEmpty()) {
            w.stringField(1, h.key);
        }
        if (h.value != null && !h.value.isEmpty()) {
            w.stringField(2, h.value);
        }
        return w.toByteArray();
    }

    public static Header decodeHeader(byte[] data) {
        Header h = new Header();
        Proto.Reader r = new Proto.Reader(data);
        while (!r.done()) {
            Proto.Key k = r.readKey();
            switch (k.fieldNumber) {
                case 1 -> h.key = r.readStringField("Header.key", k.wireType);
                case 2 -> h.value = r.readStringField("Header.value", k.wireType);
                default -> r.skipField(k.wireType);
            }
        }
        return h;
    }

    // ---- ApplicationRequest ----

    public static byte[] encodeApplicationRequest(ApplicationRequest req) {
        Proto.Writer w = new Proto.Writer();
        if (req.verb != null && !req.verb.isEmpty()) {
            w.stringField(1, req.verb);
        }
        if (req.path != null && !req.path.isEmpty()) {
            w.stringField(2, req.path);
        }
        if (req.headers != null) {
            for (Header h : req.headers) {
                w.delimitedField(3, encodeHeader(h));
            }
        }
        if (req.body != null && req.body.length > 0) {
            w.bytesField(4, req.body);
        }
        if (req.endBody) {
            w.boolField(5, true);
        }
        return w.toByteArray();
    }

    public static ApplicationRequest decodeApplicationRequest(byte[] data) {
        ApplicationRequest req = new ApplicationRequest();
        Proto.Reader r = new Proto.Reader(data);
        while (!r.done()) {
            Proto.Key k = r.readKey();
            switch (k.fieldNumber) {
                case 1 -> req.verb = r.readStringField("ApplicationRequest.verb", k.wireType);
                case 2 -> req.path = r.readStringField("ApplicationRequest.path", k.wireType);
                case 3 -> req.headers.add(decodeHeader(
                        r.readBytesField("ApplicationRequest.headers", k.wireType)));
                case 4 -> req.body = r.readBytesField("ApplicationRequest.body", k.wireType);
                case 5 -> req.endBody = r.readVarintField("ApplicationRequest.end_body", k.wireType) != 0;
                default -> r.skipField(k.wireType);
            }
        }
        return req;
    }

    // ---- ApplicationResponse ----

    public static byte[] encodeApplicationResponse(ApplicationResponse resp) {
        Proto.Writer w = new Proto.Writer();
        if (resp.status != 0) {
            w.int32Field(1, resp.status);
        }
        if (resp.headers != null) {
            for (Header h : resp.headers) {
                w.delimitedField(2, encodeHeader(h));
            }
        }
        if (resp.body != null && resp.body.length > 0) {
            w.bytesField(3, resp.body);
        }
        if (resp.endBody) {
            w.boolField(4, true);
        }
        return w.toByteArray();
    }

    public static ApplicationResponse decodeApplicationResponse(byte[] data) {
        ApplicationResponse resp = new ApplicationResponse();
        Proto.Reader r = new Proto.Reader(data);
        while (!r.done()) {
            Proto.Key k = r.readKey();
            switch (k.fieldNumber) {
                case 1 -> resp.status = Proto.decodeInt32(
                        r.readVarintField("ApplicationResponse.status", k.wireType));
                case 2 -> resp.headers.add(decodeHeader(
                        r.readBytesField("ApplicationResponse.headers", k.wireType)));
                case 3 -> resp.body = r.readBytesField("ApplicationResponse.body", k.wireType);
                case 4 -> resp.endBody = r.readVarintField("ApplicationResponse.end_body", k.wireType) != 0;
                default -> r.skipField(k.wireType);
            }
        }
        return resp;
    }

    // ---- BodyChunk ----

    public static byte[] encodeBodyChunk(BodyChunk chunk) {
        Proto.Writer w = new Proto.Writer();
        if (chunk.data != null && chunk.data.length > 0) {
            w.bytesField(1, chunk.data);
        }
        if (chunk.endBody) {
            w.boolField(2, true);
        }
        return w.toByteArray();
    }

    public static BodyChunk decodeBodyChunk(byte[] data) {
        BodyChunk chunk = new BodyChunk();
        Proto.Reader r = new Proto.Reader(data);
        while (!r.done()) {
            Proto.Key k = r.readKey();
            switch (k.fieldNumber) {
                case 1 -> chunk.data = r.readBytesField("BodyChunk.data", k.wireType);
                case 2 -> chunk.endBody = r.readVarintField("BodyChunk.end_body", k.wireType) != 0;
                default -> r.skipField(k.wireType);
            }
        }
        return chunk;
    }

    // ---- Reset ----

    public static byte[] encodeReset(Reset reset) {
        ResetCode code = reset.code == null ? ResetCode.UNSPECIFIED : ResetCode.fromValue(reset.code.value());
        Proto.Writer w = new Proto.Writer();
        if (code != ResetCode.UNSPECIFIED) {
            w.int32Field(1, code.value());
        }
        if (reset.reason != null && !reset.reason.isEmpty()) {
            w.stringField(2, reset.reason);
        }
        return w.toByteArray();
    }

    public static Reset decodeReset(byte[] data) {
        Reset reset = new Reset();
        Proto.Reader r = new Proto.Reader(data);
        while (!r.done()) {
            Proto.Key k = r.readKey();
            switch (k.fieldNumber) {
                case 1 -> reset.code = ResetCode.fromValue(
                        Proto.decodeInt32(r.readVarintField("Reset.code", k.wireType)));
                case 2 -> reset.reason = r.readStringField("Reset.reason", k.wireType);
                default -> r.skipField(k.wireType);
            }
        }
        return reset;
    }

    // ---- ServiceFrame ----

    public static byte[] encodeServiceFrame(ServiceFrame frame) {
        Proto.Writer w = new Proto.Writer();
        if (frame.streamId != 0) {
            w.int64Field(1, frame.streamId);
        }
        String kind = frame.kind == null ? "" : frame.kind;
        switch (kind) {
            case "" -> {
                if (frame.request != null || frame.response != null
                        || frame.bodyChunk != null || frame.reset != null) {
                    throw new ProtoError("ServiceFrame value provided without kind");
                }
                return w.toByteArray();
            }
            case ServiceFrame.KIND_REQUEST -> {
                if (frame.request == null) {
                    throw new ProtoError("ServiceFrame request value has wrong type");
                }
                return w.delimitedField(2, encodeApplicationRequest(frame.request)).toByteArray();
            }
            case ServiceFrame.KIND_RESPONSE -> {
                if (frame.response == null) {
                    throw new ProtoError("ServiceFrame response value has wrong type");
                }
                return w.delimitedField(3, encodeApplicationResponse(frame.response)).toByteArray();
            }
            case ServiceFrame.KIND_BODY_CHUNK -> {
                if (frame.bodyChunk == null) {
                    throw new ProtoError("ServiceFrame body_chunk value has wrong type");
                }
                return w.delimitedField(4, encodeBodyChunk(frame.bodyChunk)).toByteArray();
            }
            case ServiceFrame.KIND_RESET -> {
                if (frame.reset == null) {
                    throw new ProtoError("ServiceFrame reset value has wrong type");
                }
                return w.delimitedField(5, encodeReset(frame.reset)).toByteArray();
            }
            default -> throw new ProtoError("unknown ServiceFrame kind");
        }
    }

    public static ServiceFrame decodeServiceFrame(byte[] data) {
        ServiceFrame frame = new ServiceFrame();
        Proto.Reader r = new Proto.Reader(data);
        while (!r.done()) {
            Proto.Key k = r.readKey();
            switch (k.fieldNumber) {
                case 1 -> frame.streamId = Proto.decodeInt64(
                        r.readVarintField("ServiceFrame.stream_id", k.wireType));
                case 2 -> {
                    frame.request = decodeApplicationRequest(
                            r.readBytesField("ServiceFrame.request", k.wireType));
                    frame.kind = ServiceFrame.KIND_REQUEST;
                }
                case 3 -> {
                    frame.response = decodeApplicationResponse(
                            r.readBytesField("ServiceFrame.response", k.wireType));
                    frame.kind = ServiceFrame.KIND_RESPONSE;
                }
                case 4 -> {
                    frame.bodyChunk = decodeBodyChunk(
                            r.readBytesField("ServiceFrame.body_chunk", k.wireType));
                    frame.kind = ServiceFrame.KIND_BODY_CHUNK;
                }
                case 5 -> {
                    frame.reset = decodeReset(r.readBytesField("ServiceFrame.reset", k.wireType));
                    frame.kind = ServiceFrame.KIND_RESET;
                }
                default -> r.skipField(k.wireType);
            }
        }
        return frame;
    }

    // ---- ServiceRequest ----

    public static byte[] encodeServiceRequest(ServiceRequest request) {
        ServiceType service = request.service == null
                ? ServiceType.DAEMON : ServiceType.fromValue(request.service.value());
        Proto.Writer w = new Proto.Writer();
        if (service != ServiceType.DAEMON) {
            w.varintField(1, (long) service.value());
        }
        if (request.payload != null && request.payload.length > 0) {
            w.bytesField(2, request.payload);
        }
        return w.toByteArray();
    }

    public static ServiceRequest decodeServiceRequest(byte[] data) {
        ServiceRequest request = new ServiceRequest();
        Proto.Reader r = new Proto.Reader(data);
        while (!r.done()) {
            Proto.Key k = r.readKey();
            switch (k.fieldNumber) {
                case 1 -> request.service = ServiceType.fromValue(
                        Proto.decodeInt32(r.readVarintField("ServiceRequest.service", k.wireType)));
                case 2 -> request.payload = r.readBytesField("ServiceRequest.payload", k.wireType);
                default -> r.skipField(k.wireType);
            }
        }
        return request;
    }

    // ---- ServiceResponse ----

    /** Encodes a service response envelope; an empty payload encodes to zero bytes. */
    public static byte[] encodeServiceResponse(ServiceResponse response) {
        if (response.payload == null || response.payload.length == 0) {
            return new byte[0];
        }
        return new Proto.Writer().bytesField(1, response.payload).toByteArray();
    }

    public static ServiceResponse decodeServiceResponse(byte[] data) {
        ServiceResponse response = new ServiceResponse();
        Proto.Reader r = new Proto.Reader(data);
        while (!r.done()) {
            Proto.Key k = r.readKey();
            switch (k.fieldNumber) {
                case 1 -> response.payload = r.readBytesField("ServiceResponse.payload", k.wireType);
                default -> r.skipField(k.wireType);
            }
        }
        return response;
    }
}
