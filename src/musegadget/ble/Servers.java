package musegadget.ble;

import java.util.List;
import java.util.function.Consumer;
import java.util.function.IntSupplier;
import java.util.function.LongConsumer;

import musegadget.MuseGadgetException;

/**
 * Constants and helpers for the platform BLE GATT server seam; mirrors
 * Go's ble/server.go (reference: {@code musegadget.ble_server}).
 *
 * <p>No BLE transport is implemented in this pure-JDK build: the default
 * factory ({@link StubFactory}) honestly reports {@link #ERR_UNAVAILABLE}.
 * A platform backend (e.g. Android's BluetoothGattServer) supplies a
 * {@link ServerFactory} instead. All protocol logic above the transport
 * lives in {@link Setup}.
 */
public final class Servers {
    private Servers() {
    }

    // GATT UUIDs of the setup service, from the reference's ble_server.py.
    public static final String SERVICE_UUID = "7fdd3d1c-38ea-46cf-8b46-314ecf5f240c";
    /** Write / write-without-response. */
    public static final String RX_CHARACTERISTIC_UUID = "4d593029-28a2-4a6e-a1f0-3c2d5e8f9b01";
    /** Read / notify. */
    public static final String TX_CHARACTERISTIC_UUID = "d75dc4ca-7b2b-4e9c-8f0a-1d2e3f4a5b6c";

    /** Assumed MTU before the central negotiates a larger one. */
    public static final int ASSUMED_MTU = Framing.DEFAULT_ATT_MTU;

    /**
     * Reported by the default factory on platforms without a GATT server
     * implementation in this build. On Linux the reference uses BlueZ over
     * D-Bus; on Android the app supplies a ServerFactory backed by
     * BluetoothGattServer and injects it instead. All protocol logic above
     * the transport is implemented and tested; only this last platform hop
     * is stubbed.
     */
    public static final MuseGadgetException ERR_UNAVAILABLE = new MuseGadgetException(
            "musegadget: no BLE GATT server in this build (Linux/BlueZ backend not implemented); "
                    + "inject a ble.ServerFactory, e.g. the Android BluetoothGattServer backend");

    /** The shared stub factory instance (Go's {@code StubFactory} value). */
    public static final ServerFactory STUB_FACTORY = new StubFactory();

    /**
     * Adapts plain callbacks (as an Android BluetoothGattServer bridge
     * provides) to the {@link Transport} interface: each packet is handed
     * to {@link #sendPacketFunc} one at a time, in order. Fields are
     * public and mutable, mirroring the Go CallbackTransport struct.
     */
    public static final class CallbackTransport implements Transport {
        /** Called once per packet, in order. Required. */
        public Consumer<byte[]> sendPacketFunc;
        /** Current ATT MTU; when null, {@link #ASSUMED_MTU} is reported. */
        public IntSupplier mtuFunc;
        /** Drops the connection after the delay (milliseconds); may be null. */
        public LongConsumer disconnectFunc;

        public CallbackTransport() {
        }

        public CallbackTransport(Consumer<byte[]> sendPacketFunc, IntSupplier mtuFunc,
                LongConsumer disconnectFunc) {
            this.sendPacketFunc = sendPacketFunc;
            this.mtuFunc = mtuFunc;
            this.disconnectFunc = disconnectFunc;
        }

        @Override
        public void sendPackets(List<byte[]> packets) {
            for (byte[] packet : packets) {
                sendPacketFunc.accept(packet);
            }
        }

        @Override
        public int mtu() {
            if (mtuFunc == null) {
                return ASSUMED_MTU;
            }
            return mtuFunc.getAsInt();
        }

        @Override
        public void disconnect(long delayMillis) {
            if (disconnectFunc != null) {
                disconnectFunc.accept(delayMillis);
            }
        }
    }
}
