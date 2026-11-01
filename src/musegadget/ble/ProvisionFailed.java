package musegadget.ble;

import musegadget.MuseGadgetException;

/**
 * Reports that setup could not finish; {@link #status} is what the app is
 * told. Mirrors Go's ble.ProvisionFailed.
 */
public class ProvisionFailed extends MuseGadgetException {
    public final String status;

    public ProvisionFailed(String status) {
        super(status);
        this.status = status;
    }
}
