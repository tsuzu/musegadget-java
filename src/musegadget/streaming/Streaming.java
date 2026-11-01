package musegadget.streaming;

/**
 * Constants for the streaming package, mirroring musegadget.streaming in
 * the Go port (and musegadget.streaming in the reference Python SDK):
 * bounded, duplex HTTP response streams over a link session, plus the
 * NDJSON record reader.
 *
 * <p>A slow consumer fails its own stream rather than blocking control or
 * other requests on the multiplexed connection. Callers must close
 * streams, including when they abandon a response before EOF.
 *
 * <p>Context note: Go's {@code context.Context} has no Java counterpart
 * here. Blocking calls in this package ({@link StreamingRequest}) wait on
 * the stream's condition with an optional timeout in milliseconds
 * (0 = wait indefinitely); a stream can always be woken by closing or
 * failing it. Timeout expiry raises a {@code MuseGadgetException} with
 * the message "context deadline exceeded", mirroring ctx.Err().
 */
public final class Streaming {
    public static final int MAX_BUFFER_BYTES = 2 * 1024 * 1024;
    public static final int MAX_BUFFER_CHUNKS = 256;
    public static final int MAX_LINE_BYTES = 1024 * 1024;
    public static final int MAX_ERROR_BYTES = 64 * 1024;
    public static final int MAX_SEND_BYTES = 64 * 1024;

    private Streaming() {
    }
}
