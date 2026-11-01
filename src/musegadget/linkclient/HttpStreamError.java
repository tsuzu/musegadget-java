package musegadget.linkclient;

import musegadget.MuseGadgetException;

/**
 * Reports that Muse refused an HTTP request carried by the Noise
 * session. Mirrors linkclient.HttpStreamError in the Go port.
 */
public class HttpStreamError extends MuseGadgetException {
    public final int status;
    public final String path;

    public HttpStreamError(int status, String path) {
        super("Muse request " + path + " failed: HTTP " + status);
        this.status = status;
        this.path = path;
    }
}
