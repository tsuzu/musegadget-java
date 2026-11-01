package musegadget.linkclient;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

import musegadget.MuseGadgetException;
import musegadget.noise.DecryptedFrame;
import musegadget.noise.Header;

/**
 * A live HTTP response stream from {@link Session#streamHTTP}. Read
 * chunks with {@link #next}, then {@link #close}. Mirrors
 * linkclient.HTTPStream in the Go port.
 */
public final class HttpStream {
    final Impl impl;
    private final Session session;
    final long streamId;
    private boolean closed;

    HttpStream(Impl impl, Session session, long streamId) {
        this.impl = impl;
        this.session = session;
        this.streamId = streamId;
    }

    /** The response status (valid once the stream is open). */
    public int status() {
        return impl.status;
    }

    /** The response headers (valid once the stream is open). */
    public List<Header> headers() {
        return impl.headers;
    }

    /** Returns the next buffered chunk, or {@code null} at the end (Go's io.EOF). */
    public byte[] next() {
        return impl.next(0);
    }

    /** Like {@link #next()} but gives up after timeoutMs (0 = wait indefinitely). */
    public byte[] next(long timeoutMs) {
        return impl.next(timeoutMs);
    }

    /** Cancels the request if it has not ended, as the reference's context manager exit does. */
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        session.removeStream(streamId);
        boolean ended;
        boolean resetRequested;
        impl.lock.lock();
        try {
            ended = impl.ended;
            resetRequested = impl.resetRequested;
        } finally {
            impl.lock.unlock();
        }
        if (!ended && !resetRequested) {
            impl.resetRequested = true;
            session.resetStream(streamId);
        }
        impl.closeInternal();
    }

    /**
     * A response stream with headers and bounded byte chunks dispatched
     * by the reader. Mirrors the unexported httpStream in the Go port.
     */
    static final class Impl {
        int status;
        List<Header> headers = List.of();
        boolean resetRequested;

        final ReentrantLock lock = new ReentrantLock();
        private final Condition changed = lock.newCondition();
        private boolean readySet;
        private RuntimeException readyErr;
        boolean ended;
        private boolean finished;
        private final ArrayDeque<byte[]> chunks = new ArrayDeque<>();
        private int buffered;
        private RuntimeException error;
        private final int maxBuffer;

        Impl(int maxBuffer) {
            this.maxBuffer = maxBuffer;
        }

        private void signalLocked() {
            changed.signalAll();
        }

        /**
         * Returns false when the session should reset this stream
         * (consumer fell behind, or body arrived before headers).
         */
        boolean onFrame(DecryptedFrame frame) {
            lock.lock();
            try {
                if (finished) {
                    return true;
                }
                // Frame kind values are the noise package's frame-kind
                // strings, as in the Go port.
                if ("reset".equals(frame.kind)) {
                    ended = true;
                    failLocked(new MuseGadgetException("Muse response stream reset"));
                    return true;
                }
                byte[] data;
                boolean endedNow;
                if ("response".equals(frame.kind)) {
                    status = frame.response.status;
                    headers = frame.response.headers != null ? frame.response.headers : List.of();
                    if (!readySet) {
                        readySet = true;
                    }
                    signalLocked();
                    data = frame.response.body;
                    endedNow = frame.response.endBody;
                } else {
                    if (!readySet) {
                        failLocked(new MuseGadgetException("Muse response body arrived without headers"));
                        return false;
                    }
                    data = frame.bodyChunk.data;
                    endedNow = frame.bodyChunk.endBody;
                }
                if (data != null && data.length > 0) {
                    if (buffered + data.length > maxBuffer) {
                        failLocked(new MuseGadgetException("Muse response consumer fell behind"));
                        return false;
                    }
                    buffered += data.length;
                    int offset = 0;
                    byte[] last = chunks.peekLast();
                    if (last != null && last.length < LinkClient.STREAM_CHUNK_BYTES) {
                        chunks.pollLast();
                        int take = Math.min(LinkClient.STREAM_CHUNK_BYTES - last.length, data.length);
                        byte[] merged = Arrays.copyOf(last, last.length + take);
                        System.arraycopy(data, 0, merged, last.length, take);
                        chunks.addLast(merged);
                        offset = take;
                    }
                    while (offset < data.length) {
                        int end = Math.min(offset + LinkClient.STREAM_CHUNK_BYTES, data.length);
                        chunks.addLast(Arrays.copyOfRange(data, offset, end));
                        offset = end;
                    }
                    signalLocked();
                }
                if (endedNow) {
                    ended = true;
                    finished = true;
                    signalLocked();
                }
                return true;
            } finally {
                lock.unlock();
            }
        }

        void fail(RuntimeException err) {
            lock.lock();
            try {
                failLocked(err);
            } finally {
                lock.unlock();
            }
        }

        private void failLocked(RuntimeException err) {
            if (finished) {
                return;
            }
            finished = true;
            if (!readySet) {
                readySet = true;
                readyErr = err;
            }
            chunks.clear();
            buffered = 0;
            error = err;
            signalLocked();
        }

        void closeInternal() {
            lock.lock();
            try {
                if (!readySet) {
                    readySet = true;
                    readyErr = new MuseGadgetException("stream closed before response");
                }
                finished = true;
                error = null;
                chunks.clear();
                buffered = 0;
                signalLocked();
            } finally {
                lock.unlock();
            }
        }

        private boolean awaitChange(long deadlineNanos) {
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

        /** Waits for the response head. Caller does not hold the lock. */
        void ready(long timeoutMs) {
            long deadline = timeoutMs > 0 ? System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs) : 0;
            while (true) {
                lock.lock();
                try {
                    if (readySet) {
                        if (readyErr != null) {
                            throw readyErr;
                        }
                        return;
                    }
                    if (finished) {
                        if (error != null) {
                            throw error;
                        }
                        throw new MuseGadgetException("stream closed before response");
                    }
                    if (!awaitChange(deadline)) {
                        throw new MuseGadgetException("context deadline exceeded");
                    }
                } finally {
                    lock.unlock();
                }
            }
        }

        /** Returns the next buffered chunk, or {@code null} at the end (Go's io.EOF). */
        byte[] next(long timeoutMs) {
            long deadline = timeoutMs > 0 ? System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs) : 0;
            while (true) {
                lock.lock();
                try {
                    if (!chunks.isEmpty()) {
                        byte[] chunk = chunks.pollFirst();
                        buffered -= chunk.length;
                        return chunk;
                    }
                    if (error != null) {
                        throw error;
                    }
                    if (finished) {
                        return null;
                    }
                    if (!awaitChange(deadline)) {
                        throw new MuseGadgetException("context deadline exceeded");
                    }
                } finally {
                    lock.unlock();
                }
            }
        }
    }
}
