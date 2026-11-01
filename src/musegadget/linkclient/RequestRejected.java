package musegadget.linkclient;

import musegadget.MuseGadgetException;

/**
 * Reports that Muse refused a conversation request. {@code status} is
 * the HTTP status, or null when the result carried none. Mirrors
 * linkclient.RequestRejected in the Go port.
 */
public class RequestRejected extends MuseGadgetException {
    public final Integer status;

    public RequestRejected(Integer status) {
        super("Muse rejected conversation request: HTTP " + (status == null ? "<nil>" : status));
        this.status = status;
    }
}
