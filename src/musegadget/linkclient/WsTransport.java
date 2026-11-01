package musegadget.linkclient;

import java.util.Map;

/**
 * Opens WebSocket connections for {@link Session}. The production
 * implementation is {@link JdkWsTransport} (java.net.http.WebSocket);
 * tests substitute an in-memory transport. A refused upgrade is
 * reported as a {@link WsConnectException} carrying the HTTP status, so
 * the session can map 401/403 to its outcomes.
 */
public interface WsTransport {
    WsConn connect(String url, Map<String, String> headers);
}
