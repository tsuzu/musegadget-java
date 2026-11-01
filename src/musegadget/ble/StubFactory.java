package musegadget.ble;

import java.util.function.Consumer;

/**
 * A {@link ServerFactory} that always reports {@link Servers#ERR_UNAVAILABLE}:
 * this build has no BLE GATT server backend. Mirrors Go's ble.StubFactory.
 */
public final class StubFactory implements ServerFactory {
    @Override
    public Server create(String name, Consumer<byte[]> onWrite, Runnable onDisconnect) {
        throw Servers.ERR_UNAVAILABLE;
    }
}
