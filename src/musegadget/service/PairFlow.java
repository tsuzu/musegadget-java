package musegadget.service;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;

import musegadget.MuseGadgetException;
import musegadget.ble.Credentials;
import musegadget.ble.Network;
import musegadget.ble.ProvisionFailed;
import musegadget.ble.Server;
import musegadget.ble.ServerFactory;
import musegadget.ble.Setup;
import musegadget.ble.StubFactory;
import musegadget.config.Config;
import musegadget.executor.Executor;
import musegadget.identity.Identity;
import musegadget.museapi.MuseApi;

/**
 * Opens a BLE setup window until the app pairs this device or the
 * window times out; port of musegadget.pair / Go service/pair.go.
 *
 * <p>The pairing protocol itself lives in musegadget.pairing and the
 * GATT setup controller in musegadget.ble.Setup; this class is the
 * orchestration: already-paired and SDK-token checks, the setup window
 * callback, and verify-and-save of provisioned credentials. When the
 * injected ServerFactory is the stub (no BLE transport in this build),
 * its error (Servers.ERR_UNAVAILABLE) propagates to the caller
 * unchanged — pairing never pretends to have opened a window it did
 * not open.
 *
 */
public final class PairFlow {
    private PairFlow() {
    }

    /** The default pair window, in seconds. */
    public static final int DEFAULT_SETUP_WINDOW_S = 600;
    /** Delay after a completed setup, so the app receives the final
     * status before the GATT server goes away. */
    public static final Duration BLE_SHUTDOWN_DELAY = Duration.ofMillis(1500);

    /** How a pair attempt ended (Go: PairOutcome). */
    public enum PairOutcome {
        PAIRED("paired"),
        ALREADY_PAIRED("already_paired"),
        INVALID_SDK_TOKEN("invalid_sdk_token"),
        WINDOW_CLOSED("window_closed");

        public final String value;

        PairOutcome(String value) {
            this.value = value;
        }

        @Override
        public String toString() {
            return value;
        }
    }

    /** Tells the user how to pair while the window is open. */
    public record SetupWindow(String bleName, int timeoutS, boolean hasSdkToken) {
    }

    /** Configures one pair call (Go: PairOptions). */
    public static final class Options {
        public Identity identity;
        /** Defaults to Config.stateDir(). */
        public String stateDir;
        public String sdkToken = "";
        /** Defaults to 600s. */
        public Duration timeout;
        public boolean force;
        /** Builds the platform GATT server; null uses the stub factory. */
        public ServerFactory factory;
        /** Supplies connectivity; null uses NetworkCheck. */
        public Network network;
        /** Called once with the setup window before advertising starts;
         * null logs it. */
        public Consumer<SetupWindow> onOpen;
        /** Supplies wall-clock time; null uses Instant.now. */
        public Supplier<Instant> now;

        String stateDir() {
            return stateDir != null && !stateDir.isEmpty() ? stateDir : Config.stateDir();
        }

        Instant now() {
            return now != null ? now.get() : Instant.now();
        }
    }

    /**
     * Opens the setup window. Returns PAIRED once the app has
     * provisioned this device, or WINDOW_CLOSED when the window
     * expires first. A stubbed or failing BLE factory's exception
     * propagates.
     */
    public static PairOutcome pair(Options opts) {
        String stateDir = opts.stateDir();
        if (!opts.force) {
            Map<String, Object> existing = Config.loadJSON(Config.PAIRING_FILE, stateDir);
            if (existing != null) {
                return PairOutcome.ALREADY_PAIRED;
            }
        }
        String sdkToken = opts.sdkToken == null ? "" : opts.sdkToken;
        if (!sdkToken.isEmpty() && !Config.validSDKToken(sdkToken)) {
            return PairOutcome.INVALID_SDK_TOKEN;
        }
        Duration timeout = opts.timeout;
        if (timeout == null || timeout.isZero() || timeout.isNegative()) {
            timeout = Duration.ofSeconds(DEFAULT_SETUP_WINDOW_S);
        }
        Network network = opts.network != null ? opts.network : new NetworkCheck();
        ServerFactory factory = opts.factory != null ? opts.factory : new StubFactory();

        musegadget.pairing.Options pairingOptions = new musegadget.pairing.Options();
        pairingOptions.nodeId = opts.identity.nodeID();
        pairingOptions.deviceId = opts.identity.deviceID();
        pairingOptions.mac = opts.identity.mac;
        pairingOptions.firmwareVersion = Executor.VERSION;
        pairingOptions.sdkToken = sdkToken;
        musegadget.pairing.Session session = new musegadget.pairing.Session(pairingOptions);

        Setup.ProvisionFunc provision = (creds, commit) -> verifyAndSave(opts, creds, commit);

        CountDownLatch completed = new CountDownLatch(1);
        AtomicReference<Setup.Controller> controllerRef = new AtomicReference<>();
        Server server = factory.create(opts.identity.bleName(),
                packet -> {
                    Setup.Controller controller = controllerRef.get();
                    if (controller != null) {
                        controller.onWrite(packet);
                    }
                },
                () -> {
                    Setup.Controller controller = controllerRef.get();
                    if (controller != null) {
                        controller.onDisconnect();
                    }
                });
        Setup.Controller controller = new Setup.Controller(session, opts.identity,
                Executor.VERSION, server, network,
                provision, completed::countDown);
        controllerRef.set(controller);

        SetupWindow window = new SetupWindow(opts.identity.bleName(),
                (int) timeout.toSeconds(), !sdkToken.isEmpty());
        if (opts.onOpen != null) {
            opts.onOpen.accept(window);
        } else {
            Service.log("pairing window open for " + window.timeoutS()
                    + "s; connect to " + window.bleName() + " in the Muse app");
        }

        controller.start();
        AtomicReference<RuntimeException> runError = new AtomicReference<>();
        CountDownLatch serverDone = new CountDownLatch(1);
        Thread serverThread = new Thread(() -> {
            try {
                server.run();
            } catch (RuntimeException e) {
                runError.set(e);
            } finally {
                serverDone.countDown();
            }
        });
        serverThread.setDaemon(true);
        serverThread.start();
        try {
            long deadline = System.nanoTime() + timeout.toNanos();
            while (true) {
                if (completed.getCount() == 0) {
                    // Give the final status time to reach the app before
                    // the server goes away.
                    try {
                        Thread.sleep(BLE_SHUTDOWN_DELAY.toMillis());
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return PairOutcome.PAIRED;
                }
                if (serverDone.getCount() == 0) {
                    RuntimeException error = runError.get();
                    if (error != null) {
                        throw error;
                    }
                    return PairOutcome.WINDOW_CLOSED;
                }
                if (System.nanoTime() >= deadline) {
                    return PairOutcome.WINDOW_CLOSED;
                }
                try {
                    completed.await(50, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return PairOutcome.WINDOW_CLOSED;
                }
            }
        } finally {
            controller.stop();
            server.stop();
        }
    }

    /**
     * Checks provisioned credentials against the API (the account must
     * have a Muse VM) and persists the pairing record through the
     * controller's commit lock. (Go: verifyAndSave.)
     */
    static void verifyAndSave(Options opts, Credentials creds,
                              java.util.function.Function<Supplier<Boolean>, Boolean> commit) {
        String apiURL = creds.apiUrl != null && creds.apiUrl.startsWith("https://") ? creds.apiUrl : "";
        String apiURLV2 = creds.apiUrlV2 != null && creds.apiUrlV2.startsWith("https://") ? creds.apiUrlV2 : "";
        MuseApi.FetchResult fetched =
                MuseApi.fetchVMsWithStatus(creds.accessToken, MuseApi.apiRoot(apiURLV2));
        if (fetched.vms() == null || fetched.vms().isEmpty()) {
            throw new ProvisionFailed("auth_failed");
        }
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("access_token", creds.accessToken);
        record.put("refresh_token", creds.refreshToken);
        record.put("token_type", "device");
        record.put("username", creds.username);
        record.put("api_url", apiURL);
        record.put("api_url_v2", apiURLV2);
        record.put("noise_host", creds.noiseHost);
        record.put("access_token_saved_at", opts.now().getEpochSecond());
        record.put("sdk_token_hint", Config.sdkTokenHint(opts.sdkToken == null ? "" : opts.sdkToken));
        boolean saved = Boolean.TRUE.equals(commit.apply(() -> {
            try {
                Config.saveJSON(Config.PAIRING_FILE, record, opts.stateDir());
                return true;
            } catch (RuntimeException e) {
                return false;
            }
        }));
        if (!saved) {
            throw new ProvisionFailed("error_storage");
        }
    }

    // Referenced so the dependency is explicit: factory failures
    // (including the stub's ERR_UNAVAILABLE) are MuseGadgetExceptions
    // and propagate out of pair() untouched.
    @SuppressWarnings("unused")
    private static final Class<?> FACTORY_ERROR = MuseGadgetException.class;
}
