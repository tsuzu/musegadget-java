package musegadget.ble;

/**
 * A platform BLE GATT server for the setup service. It is also the
 * controller's {@link Transport}. {@link #run()} blocks until
 * {@link #stop()}; the callbacks given to the {@link ServerFactory}
 * deliver received packets and disconnections to the setup controller.
 * Mirrors Go's ble.Server.
 */
public interface Server extends Transport {
    /** Runs the server; blocks until stopped. */
    void run();

    /** Stops the server; {@link #run()} returns. */
    void stop();
}
