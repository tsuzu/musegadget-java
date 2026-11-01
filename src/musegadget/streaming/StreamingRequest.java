package musegadget.streaming;

import java.io.ByteArrayOutputStream;
import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

import musegadget.MuseGadgetException;
import musegadget.noise.DecryptedFrame;
import musegadget.noise.Header;
import musegadget.noise.Transport;

/**
 * One request with independent input and output lifetimes; one reader.
 * Mirrors streaming.StreamingRequest in the Go port.
 *
 * <p>Go's {@code context.Context} parameters are replaced by blocking
 * waits with an optional timeout in milliseconds (0 = wait
 * indefinitely); closing or failing the stream wakes any waiter. A read
 * returns {@code null} at clean EOF (Go's io.EOF).
 */
public final class StreamingRequest {
    private final StreamingSession session;
    public final long streamId;
    public final int maxBufferBytes;
    public final int maxBufferChunks;

    private final ReentrantLock lock = new ReentrantLock();
    private final Condition changed = lock.newCondition();
    private final ReentrantLock endLock = new ReentrantLock();

    // All guarded by lock.
    private Integer status;
    private List<Header> headers = List.of();
    private final ArrayDeque<byte[]> chunks = new ArrayDeque<>();
    private int bufferedBytes;
    private RuntimeException error;
    private boolean ended;
    private boolean closed;
    private boolean inputClosed; // EOF intent blocks new body producers immediately.
    private boolean inputEOFSent;
    private boolean closeComplete;

    /** Creates a StreamingRequest, registered (by the caller) on a session. */
    public StreamingRequest(StreamingSession session, long streamId, int maxBufferBytes, int maxBufferChunks) {
        this.session = session;
        this.streamId = streamId;
        this.maxBufferBytes = maxBufferBytes;
        this.maxBufferChunks = maxBufferChunks;
    }

    /** The response status once the head arrived, else null. */
    public Integer status() {
        lock.lock();
        try {
            return status;
        } finally {
            lock.unlock();
        }
    }

    /** The response headers once the head arrived (never null). */
    public List<Header> headers() {
        lock.lock();
        try {
            return headers;
        } finally {
            lock.unlock();
        }
    }

    /** Reports whether the response reached end_body. */
    public boolean ended() {
        lock.lock();
        try {
            return ended;
        } finally {
            lock.unlock();
        }
    }

    private static MuseGadgetException closedError() {
        return new MuseGadgetException("request stream closed");
    }

    /** The error to throw for the current state, or null. Caller holds lock. */
    private RuntimeException checkErrorLocked() {
        if (error != null) {
            return error;
        }
        if (closed) {
            return closedError();
        }
        return null;
    }

    /** Fails the stream with err, discarding buffered data. */
    public void fail(RuntimeException err) {
        lock.lock();
        try {
            if (error == null) {
                error = err;
            }
            chunks.clear();
            bufferedBytes = 0;
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }

    private void failLocked(RuntimeException err) {
        if (error == null) {
            error = err;
        }
        chunks.clear();
        bufferedBytes = 0;
        changed.signalAll();
    }

    /** Dispatches one inbound frame to the stream. */
    public void onFrame(DecryptedFrame frame) {
        lock.lock();
        try {
            if (closed || error != null) {
                return;
            }
            if (ended) {
                failLocked(new MuseGadgetException("response data after EOF"));
                return;
            }
            byte[] data;
            boolean endBody;
            // Frame kind values are the noise package's frame-kind strings
            // ("response", "body_chunk", "reset"), as in the Go port.
            switch (frame.kind) {
                case "reset" -> {
                    failLocked(new MuseGadgetException("request stream reset"));
                    return;
                }
                case "response" -> {
                    if (status != null || frame.response.status < 100 || frame.response.status > 599) {
                        failLocked(new MuseGadgetException("invalid or duplicate response head"));
                        return;
                    }
                    status = frame.response.status;
                    headers = frame.response.headers != null ? frame.response.headers : List.of();
                    data = frame.response.body;
                    endBody = frame.response.endBody;
                }
                case "body_chunk" -> {
                    if (status == null) {
                        failLocked(new MuseGadgetException("response body before head"));
                        return;
                    }
                    data = frame.bodyChunk.data;
                    endBody = frame.bodyChunk.endBody;
                }
                default -> {
                    failLocked(new MuseGadgetException("response body before head"));
                    return;
                }
            }
            if (data != null && data.length > 0) {
                if (bufferedBytes + data.length > maxBufferBytes || chunks.size() >= maxBufferChunks) {
                    failLocked(new MuseGadgetException("response stream buffer full"));
                    return;
                }
                chunks.addLast(data);
                bufferedBytes += data.length;
            }
            ended = endBody;
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Waits for a state change or the deadline. Caller holds the lock
     * (Condition.await releases it while waiting). Returns false on
     * timeout.
     */
    private boolean awaitChangeLocked(long deadlineNanos) {
        try {
            if (deadlineNanos == 0) {
                changed.await();
                return true;
            }
            long remaining = deadlineNanos - System.nanoTime();
            if (remaining <= 0) {
                return false;
            }
            changed.awaitNanos(remaining);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new MuseGadgetException("interrupted while waiting for stream", e);
        }
    }

    private static long deadline(long timeoutMs) {
        return timeoutMs > 0 ? System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs) : 0;
    }

    private static MuseGadgetException timeoutError() {
        return new MuseGadgetException("context deadline exceeded");
    }

    /** Waits indefinitely for the response head; see {@link #waitResponse(long)}. */
    public int waitResponse() {
        return waitResponse(0);
    }

    /**
     * Waits for the response head, validates the status, and returns it.
     * A non-2xx status drains up to 64 KiB of body and fails with
     * {@link HTTPStatusError}.
     */
    public int waitResponse(long timeoutMs) {
        long deadline = deadline(timeoutMs);
        int statusValue;
        while (true) {
            lock.lock();
            try {
                RuntimeException checkErr = checkErrorLocked();
                if (checkErr != null) {
                    throw checkErr;
                }
                if (status != null) {
                    statusValue = status;
                    break;
                }
                if (!awaitChangeLocked(deadline)) {
                    throw timeoutError();
                }
            } finally {
                lock.unlock();
            }
        }
        lock.lock();
        try {
            RuntimeException checkErr = checkErrorLocked();
            if (checkErr != null) {
                throw checkErr;
            }
        } finally {
            lock.unlock();
        }
        if (statusValue < 200 || statusValue >= 300) {
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            while (body.size() < Streaming.MAX_ERROR_BYTES) {
                long remainingMs = deadline == 0 ? 0
                        : Math.max(1, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
                byte[] chunk = read(remainingMs);
                if (chunk == null) {
                    break;
                }
                int take = Math.min(Streaming.MAX_ERROR_BYTES - body.size(), chunk.length);
                body.write(chunk, 0, take);
            }
            throw new HTTPStatusError(statusValue, body.toByteArray());
        }
        return statusValue;
    }

    /** Reads indefinitely; see {@link #read(long)}. */
    public byte[] read() {
        return read(0);
    }

    /**
     * Returns the next nonempty response chunk, or {@code null} at clean
     * EOF (Go's io.EOF).
     */
    public byte[] read(long timeoutMs) {
        long deadline = deadline(timeoutMs);
        while (true) {
            lock.lock();
            try {
                RuntimeException checkErr = checkErrorLocked();
                if (checkErr != null) {
                    throw checkErr;
                }
                if (!chunks.isEmpty()) {
                    byte[] chunk = chunks.pollFirst();
                    bufferedBytes -= chunk.length;
                    return chunk;
                }
                if (ended) {
                    return null;
                }
                if (!awaitChangeLocked(deadline)) {
                    throw timeoutError();
                }
            } finally {
                lock.unlock();
            }
        }
    }

    private RuntimeException checkSendErrorLocked() {
        RuntimeException err = checkErrorLocked();
        if (err != null) {
            return err;
        }
        if (inputEOFSent) {
            return new MuseGadgetException("request body already closed");
        }
        return null;
    }

    /** Sends one chunk with no extra check; see {@link #sendBody(byte[], boolean, StreamingSession.Check)}. */
    public void sendBody(byte[] data, boolean endBody) {
        sendBody(data, endBody, null);
    }

    /**
     * Sends one chunk (at most 64 KiB). The optional check runs under
     * the session's send lock before encryption.
     */
    public void sendBody(byte[] data, boolean endBody, StreamingSession.Check check) {
        if (data == null) {
            data = new byte[0];
        }
        lock.lock();
        try {
            RuntimeException err = checkErrorLocked();
            if (err != null) {
                throw err;
            }
            if (inputClosed) {
                throw new MuseGadgetException("request body already closed");
            }
        } finally {
            lock.unlock();
        }
        if (data.length > Streaming.MAX_SEND_BYTES) {
            throw new MuseGadgetException("request chunk exceeds 64 KiB");
        }
        if (endBody) {
            lock.lock();
            try {
                inputClosed = true;
            } finally {
                lock.unlock();
            }
            endLock.lock();
            try {
                sendBodyInternal(data, true, check);
            } finally {
                endLock.unlock();
            }
        } else {
            sendBodyInternal(data, false, check);
        }
    }

    private void sendBodyInternal(byte[] data, boolean endBody, StreamingSession.Check check) {
        StreamingSession.Check admissible = () -> {
            lock.lock();
            try {
                RuntimeException err = checkSendErrorLocked();
                if (err != null) {
                    throw err;
                }
                if (check != null) {
                    check.run();
                }
            } finally {
                lock.unlock();
            }
        };
        Transport transport = session.transport();
        session.sendEncrypted(() -> transport.encryptBodyChunk(streamId, data, null, endBody), admissible);
        if (endBody) {
            lock.lock();
            try {
                inputEOFSent = true;
            } finally {
                lock.unlock();
            }
        }
    }

    /** Ends only the upload side. */
    public void halfClose() {
        lock.lock();
        try {
            inputClosed = true;
        } finally {
            lock.unlock();
        }
        endLock.lock();
        try {
            boolean sent;
            lock.lock();
            try {
                RuntimeException err = checkErrorLocked();
                if (err != null) {
                    throw err;
                }
                sent = inputEOFSent;
            } finally {
                lock.unlock();
            }
            if (!sent) {
                sendBodyInternal(new byte[0], true, null);
            }
        } finally {
            endLock.unlock();
        }
    }

    /**
     * Abandons the stream: unless the response ended and the request
     * body was fully sent, it resets the stream, then unregisters it.
     */
    public void close() {
        lock.lock();
        try {
            if (closeComplete) {
                return;
            }
            closed = true;
            chunks.clear();
            bufferedBytes = 0;
            changed.signalAll();
        } finally {
            lock.unlock();
        }
        endLock.lock();
        try {
            boolean endedNow;
            boolean eofSent;
            lock.lock();
            try {
                if (closeComplete) {
                    return;
                }
                endedNow = ended;
                eofSent = inputEOFSent;
            } finally {
                lock.unlock();
            }
            if (!(endedNow && eofSent)) {
                Transport transport = session.transport();
                session.sendEncrypted(() -> transport.encryptReset(streamId, "client closed stream"), null);
            }
            lock.lock();
            try {
                closeComplete = true;
            } finally {
                lock.unlock();
            }
            session.unregisterRequest(streamId);
        } finally {
            endLock.unlock();
        }
    }
}
