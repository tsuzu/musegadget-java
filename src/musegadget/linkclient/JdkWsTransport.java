package musegadget.linkclient;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletionException;
import java.util.concurrent.LinkedBlockingQueue;

import musegadget.MuseGadgetException;

/**
 * Production {@link WsTransport} on the JDK's standard
 * java.net.http.WebSocket; no external library is involved.
 *
 * <p>Deviation from the Go port (gorilla/websocket): the WsConn
 * interface carries binary messages only, so text frames are delivered
 * as their UTF-8 bytes. The VM never sends text frames on the Noise
 * connection; if one arrived, the handshake/decryption would fail on it
 * rather than ignoring it as the Go read loop does.
 */
final class JdkWsTransport implements WsTransport {
    @Override
    public WsConn connect(String url, Map<String, String> headers) {
        JdkWsConn conn = new JdkWsConn();
        HttpClient client = HttpClient.newHttpClient();
        WebSocket.Builder builder = client.newWebSocketBuilder()
                .connectTimeout(Duration.ofMillis(LinkClient.HANDSHAKE_TIMEOUT_MS));
        headers.forEach(builder::header);
        try {
            conn.webSocket = builder.buildAsync(URI.create(url), conn.listener()).join();
        } catch (CompletionException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            if (cause instanceof WebSocketHandshakeException handshake) {
                int status = handshake.getResponse().statusCode();
                throw new WsConnectException(status, "websocket handshake failed: HTTP " + status, e);
            }
            throw new WsConnectException(null, "websocket connect failed: " + cause, e);
        }
        return conn;
    }

    private static final class JdkWsConn implements WsConn {
        private volatile WebSocket webSocket;
        private final BlockingQueue<Object> inbox = new LinkedBlockingQueue<>();
        private volatile RuntimeException terminal;

        WebSocket.Listener listener() {
            return new WebSocket.Listener() {
                private final ByteArrayOutputStream binary = new ByteArrayOutputStream();
                private final StringBuilder text = new StringBuilder();

                @Override
                public void onOpen(WebSocket ws) {
                    ws.request(1);
                }

                @Override
                public java.util.concurrent.CompletionStage<?> onBinary(WebSocket ws, ByteBuffer data, boolean last) {
                    byte[] bytes = new byte[data.remaining()];
                    data.get(bytes);
                    binary.write(bytes, 0, bytes.length);
                    if (last) {
                        inbox.add(binary.toByteArray());
                        binary.reset();
                    }
                    ws.request(1);
                    return null;
                }

                @Override
                public java.util.concurrent.CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
                    text.append(data);
                    if (last) {
                        inbox.add(text.toString().getBytes(StandardCharsets.UTF_8));
                        text.setLength(0);
                    }
                    ws.request(1);
                    return null;
                }

                @Override
                public java.util.concurrent.CompletionStage<?> onClose(WebSocket ws, int statusCode, String reason) {
                    fail(new MuseGadgetException("websocket closed: " + statusCode + " " + reason));
                    return null;
                }

                @Override
                public void onError(WebSocket ws, Throwable error) {
                    fail(new MuseGadgetException("websocket error: " + error, error));
                }
            };
        }

        private void fail(RuntimeException e) {
            if (terminal == null) {
                terminal = e;
                inbox.add(e);
            }
        }

        @Override
        public void send(byte[] data) {
            try {
                webSocket.sendBinary(ByteBuffer.wrap(data), true).join();
            } catch (RuntimeException e) {
                throw new MuseGadgetException("websocket send failed: " + e, e);
            }
        }

        @Override
        public byte[] receive() {
            RuntimeException t = terminal;
            if (t != null) {
                throw t;
            }
            Object item;
            try {
                item = inbox.take();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new MuseGadgetException("interrupted while receiving", e);
            }
            if (item instanceof RuntimeException e) {
                throw e;
            }
            return (byte[]) item;
        }

        @Override
        public void close() {
            fail(new MuseGadgetException("websocket closed"));
            WebSocket ws = webSocket;
            if (ws != null) {
                ws.abort();
            }
        }
    }
}
