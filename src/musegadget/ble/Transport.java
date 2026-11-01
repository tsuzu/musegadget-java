package musegadget.ble;

import java.util.List;

/**
 * What a BLE GATT server provides to the setup controller: framed
 * notifications out, and a way to drop the connection. Mirrors the
 * Transport interface in Go's ble/setup.go.
 */
public interface Transport {
    /** Notifies each packet in order; blocks until all are queued. */
    void sendPackets(List<byte[]> packets);

    /** The current ATT MTU. */
    int mtu();

    /** Drops the connection after {@code delayMillis}. */
    void disconnect(long delayMillis);
}
