package musegadget.ble;

import java.util.function.Consumer;

import musegadget.MuseGadgetException;

/**
 * Builds a {@link Server} advertising under the given BLE name. Mirrors
 * Go's ble.ServerFactory func type.
 */
@FunctionalInterface
public interface ServerFactory {
    /**
     * @param name         the BLE name to advertise
     * @param onWrite      called with each received packet
     * @param onDisconnect called when the client disconnects
     * @throws MuseGadgetException when no server can be created
     *         (Go's {@code (Server, error)} return)
     */
    Server create(String name, Consumer<byte[]> onWrite, Runnable onDisconnect);
}
