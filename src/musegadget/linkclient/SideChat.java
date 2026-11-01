package musegadget.linkclient;

/**
 * Reports whether Muse has a chat with a session id. A false
 * {@code exists} means the first sendChat to it creates it. Mirrors
 * linkclient.SideChat in the Go port.
 */
public final class SideChat {
    public final String sessionId;
    public final boolean exists;

    public SideChat(String sessionId, boolean exists) {
        this.sessionId = sessionId;
        this.exists = exists;
    }
}
