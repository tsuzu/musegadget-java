package musegadget.ble;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

import musegadget.identity.Identity;
import musegadget.pairing.Pairing;
import musegadget.pairing.PairingError;
import musegadget.pairing.Session;
import musegadget.wirejson.Obj;
import musegadget.wirejson.WireJson;

/**
 * BLE setup commands: the protocol logic behind the GATT characteristics;
 * mirrors {@code musegadget.ble_setup} (Go: ble/setup.go).
 *
 * <p>Independent of any BLE stack: a {@link Transport} delivers packets and
 * sends framed notifications. Messages are handled one at a time on a
 * worker thread, in arrival order, and every send happens under one lock
 * so encrypted record counters reach the phone in order.
 */
public final class Setup {
    private Setup() {
    }

    private static final Logger LOG = Logger.getLogger("musegadget.ble");

    /**
     * Verifies credentials and persists them through {@code commit} (which
     * runs the save function under the pairing lock if the provisioning
     * generation is still live; Go's
     * {@code ProvisionFunc func(creds, commit func(save func() bool) bool) error}),
     * throwing {@link ProvisionFailed} on failure. Any other exception
     * ends provisioning without a status, as in the reference.
     */
    @FunctionalInterface
    public interface ProvisionFunc {
        void provision(Credentials creds, Function<Supplier<Boolean>, Boolean> commit)
                throws Exception;
    }

    private static final Set<String> SENSITIVE_ACTIONS = Set.of(
            "provision", "provision_v2", "wifi_scan", "ota",
            "device.ota", "unpair", "set_wifi", "set_auth");

    /** Statuses that may be sent in plaintext, and only before pairing starts. */
    private static final Set<String> PLAINTEXT_STATUSES = Set.of(
            "error_encryption_required",
            "error_pairing_invalid_hello",
            "error_pairing_unavailable",
            "error_pairing_decrypt");

    private static final long DISCONNECT_AFTER_ERROR_MS = 300;

    /** Handles one BLE setup client at a time. */
    public static final class Controller {
        private final Session pairing;
        private final Identity identity;
        private final String version;
        private final Transport transport;
        private final Network network;
        private final ProvisionFunc provision;
        private final Runnable onComplete;

        private final Framing.ChunkAssembler assembler = new Framing.ChunkAssembler();
        private final MessageQueue inbox = new MessageQueue();
        private final Object txLock = new Object();
        private final Object stateLock = new Object();
        private boolean plaintextBlocked;
        private boolean provisioning;
        private Thread worker;

        /** Wires a controller to its transport and callbacks. */
        public Controller(Session pairingSession, Identity id, String version,
                Transport transport, Network network, ProvisionFunc provision,
                Runnable onComplete) {
            this.pairing = pairingSession;
            this.identity = id;
            this.version = version;
            this.transport = transport;
            this.network = network;
            this.provision = provision;
            this.onComplete = onComplete != null ? onComplete : () -> {
            };
        }

        /** Launches the message worker. */
        public synchronized void start() {
            if (worker != null) {
                return;
            }
            worker = new Thread(this::run, "ble-setup");
            worker.setDaemon(true);
            worker.start();
        }

        /** Ends the message worker after queued messages drain. */
        public void stop() {
            inbox.close();
        }

        private void run() {
            while (true) {
                byte[] message;
                try {
                    message = inbox.get();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                if (message == null) {
                    return;
                }
                try {
                    handleMessage(message, false);
                } catch (RuntimeException e) {
                    LOG.log(Level.WARNING, "musegadget: setup command failed: " + e, e);
                }
            }
        }

        /** The transport callback for one received packet. */
        public void onWrite(byte[] packet) {
            byte[] message = assembler.feed(packet);
            if (message != null) {
                inbox.put(message);
            }
        }

        /** The transport callback for a dropped connection. */
        public void onDisconnect() {
            LOG.info("musegadget: BLE client disconnected; clearing pairing session");
            assembler.reset();
            synchronized (stateLock) {
                plaintextBlocked = false;
            }
            pairing.reset();
        }

        /**
         * Dispatches one reassembled message. {@code decrypted} marks a
         * message that arrived inside a pairing_encrypted record.
         */
        public void handleMessage(byte[] raw, boolean decrypted) {
            Map<String, Object> command = decodeCommand(raw);
            if (command == null) {
                LOG.info("musegadget: invalid command JSON (" + raw.length + " bytes)");
                sendStatus("error_invalid_command", 0);
                return;
            }
            String action = WireJson.asString(command.get("action"));
            if (action == null) {
                action = "";
            }
            boolean blocked;
            synchronized (stateLock) {
                blocked = plaintextBlocked;
            }

            if (!decrypted && action.equals("pairing_client_hello")) {
                handleHello(command);
            } else if (!decrypted && action.equals("pairing_encrypted")) {
                handleRecord(command);
            } else if (action.equals("get_device_info")) {
                // Public metadata, safe in plaintext at any point.
                sendJSON(deviceInfo());
            } else if (!decrypted && blocked) {
                LOG.info("musegadget: plaintext command ignored after pairing started: " + action);
            } else if (!decrypted && SENSITIVE_ACTIONS.contains(action)) {
                sendStatus("error_encryption_required", 0);
            } else if (decrypted && action.equals("pairing_client_finished")) {
                handleClientFinished(command);
            } else if (decrypted && SENSITIVE_ACTIONS.contains(action) && !pairing.confirmed()) {
                sendStatus("error_pairing_confirm_required", 0);
            } else if (decrypted && action.equals("wifi_scan")) {
                handleWifiScan();
            } else if (decrypted && action.equals("provision_v2")) {
                handleProvision(command);
            } else {
                sendStatus("error_unknown_action", 0);
            }
        }

        private static Map<String, Object> decodeCommand(byte[] raw) {
            String text;
            try {
                text = StandardCharsets.UTF_8.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(raw)).toString();
            } catch (CharacterCodingException e) {
                return null;
            }
            try {
                return WireJson.decodeMap(text.getBytes(StandardCharsets.UTF_8));
            } catch (RuntimeException e) {
                return null;
            }
        }

        /** Builds the get_device_info reply. */
        public Obj deviceInfo() {
            Obj info = new Obj()
                    .set("type", "device_info")
                    .set("node_id", identity.nodeID())
                    .set("version", version);
            for (Obj.Pair pair : pairing.deviceInfo()) {
                info.set(pair.key, pair.value);
            }
            info.set("build_sha", "")
                    .set("network_ready", network.isOnline());
            return info;
        }

        private void handleHello(Map<String, Object> command) {
            Obj ready;
            try {
                ready = pairing.handleHello(command);
            } catch (RuntimeException e) {
                sendStatus(statusOf(e), 0);
                return;
            }
            synchronized (stateLock) {
                plaintextBlocked = true;
            }
            sendJSON(ready);
        }

        private void handleRecord(Map<String, Object> envelope) {
            String plaintext;
            try {
                plaintext = pairing.decrypt(envelope);
            } catch (RuntimeException e) {
                sendStatus(statusOf(e), 0);
                transport.disconnect(DISCONNECT_AFTER_ERROR_MS);
                return;
            }
            handleMessage(plaintext.getBytes(StandardCharsets.UTF_8), true);
        }

        private void handleClientFinished(Map<String, Object> command) {
            long generation = pairing.handleClientFinished(command);
            if (generation == 0) {
                sendStatus("error_pairing_decrypt", 0);
                transport.disconnect(DISCONNECT_AFTER_ERROR_MS);
                return;
            }
            LOG.info("musegadget: pairing confirmed (app consent)");
            sendStatus("pairing_confirmed", generation);
        }

        private void handleWifiScan() {
            List<Object> networks = new ArrayList<>();
            if (network.isOnline()) {
                networks.add(network.currentConnectionEntry());
            }
            sendEncryptedJSON(new Obj()
                    .set("type", "wifi_scan_result")
                    .set("networks", networks), 0);
        }

        private void handleProvision(Map<String, Object> command) {
            if (!(command.get("ssid") instanceof String)
                    || !(command.get("password") instanceof String)
                    || text(command, "access_token").isEmpty()
                    || text(command, "refresh_token").isEmpty()
                    || !text(command, "token_type").equals("device")) {
                sendStatus("error_missing_credentials", 0);
                return;
            }
            long generation = 0;
            String refusal = "";
            synchronized (stateLock) {
                if (provisioning) {
                    refusal = "error_operation_in_progress";
                } else {
                    generation = pairing.markProvisioning();
                    if (generation == 0) {
                        refusal = "error_pairing_confirm_required";
                    }
                    provisioning = generation != 0;
                }
            }
            // Sent after the lock is released: sendStatus takes stateLock
            // itself when the session has no keys, and the lock must not be
            // held across it (as in the reference).
            if (!refusal.isEmpty()) {
                sendStatus(refusal, 0);
                return;
            }
            Credentials credentials = new Credentials(
                    text(command, "access_token"),
                    text(command, "refresh_token"),
                    text(command, "username"),
                    text(command, "api_url"),
                    text(command, "api_url_v2"),
                    text(command, "noise_host"));
            long gen = generation;
            Thread thread = new Thread(() -> runProvision(credentials, gen), "provision");
            thread.setDaemon(true);
            thread.start();
        }

        private void runProvision(Credentials credentials, long generation) {
            try {
                sendStatus("wifi_connecting", generation);
                if (!network.isOnline()) {
                    // Stay in provisioning so the app can retry, as the firmware does.
                    pairing.extendProvisioning(generation);
                    sendStatus("wifi_failed", generation);
                    return;
                }
                sendStatus("wifi_connected", generation);

                Function<Supplier<Boolean>, Boolean> commit =
                        save -> pairing.commitProvisioning(generation,
                                () -> Boolean.TRUE.equals(save.get()));
                try {
                    provision.provision(credentials, commit);
                } catch (ProvisionFailed failed) {
                    LOG.info("musegadget: provisioning failed: " + failed.status);
                    sendStatus(failed.status, generation);
                    transport.disconnect(500);
                    return;
                } catch (Exception e) {
                    // The reference lets other failures end the provision
                    // thread without a status.
                    LOG.info("musegadget: provisioning failed: " + e);
                    return;
                }
                sendStatus("auth_ok", generation);
                LOG.info("musegadget: setup complete");
                onComplete.run();
            } finally {
                synchronized (stateLock) {
                    provisioning = false;
                }
            }
        }

        /**
         * Sends a status, encrypted when a pairing session exists. A few
         * early errors may go in plaintext, as the bare status string, only
         * before pairing starts; anything else without a session is
         * suppressed.
         */
        public void sendStatus(String status, long generation) {
            synchronized (txLock) {
                var envelope = pairing.encryptStatus(status, generation);
                if (envelope.ok) {
                    sendLocked(WireJson.marshal(envelope.envelope));
                    return;
                }
                boolean blocked;
                synchronized (stateLock) {
                    blocked = plaintextBlocked;
                }
                if (generation != 0 || blocked || !PLAINTEXT_STATUSES.contains(status)) {
                    return;
                }
                transport.sendPackets(List.of(status.getBytes(StandardCharsets.UTF_8)));
            }
        }

        /** Sends a plaintext JSON reply, chunk-framed. */
        public void sendJSON(Object obj) {
            synchronized (txLock) {
                sendLocked(WireJson.marshal(obj));
            }
        }

        /**
         * Seals a JSON reply in the pairing session; it is suppressed when
         * there is no live session for the generation.
         */
        public void sendEncryptedJSON(Object obj, long generation) {
            synchronized (txLock) {
                var envelope = pairing.encryptJSON(
                        new String(WireJson.marshal(obj), StandardCharsets.UTF_8), generation);
                if (!envelope.ok) {
                    return;
                }
                sendLocked(WireJson.marshal(envelope.envelope));
            }
        }

        private void sendLocked(byte[] data) {
            List<byte[]> packets;
            try {
                packets = Framing.encodeChunks(data, transport.mtu());
            } catch (RuntimeException e) {
                LOG.info("musegadget: cannot frame " + data.length + "-byte reply: " + e);
                return;
            }
            transport.sendPackets(packets);
        }

        private static String text(Map<String, Object> command, String key) {
            String value = WireJson.asString(command.get(key));
            return value != null ? value : "";
        }

        /**
         * Extracts the wire status from a pairing failure (Go's statusOf):
         * a {@link PairingError} carries its status; anything else is a
         * decrypt failure.
         */
        private static String statusOf(RuntimeException e) {
            if (e instanceof PairingError pairingError) {
                return pairingError.status;
            }
            return Pairing.STATUS_DECRYPT;
        }
    }

    /** An unbounded FIFO for reassembled setup messages (Go's messageQueue). */
    private static final class MessageQueue {
        private final List<byte[]> items = new ArrayList<>();
        private boolean closed;

        synchronized void put(byte[] message) {
            items.add(message);
            notifyAll();
        }

        /** Returns the next message, or null once closed and drained. */
        synchronized byte[] get() throws InterruptedException {
            while (items.isEmpty() && !closed) {
                wait();
            }
            if (items.isEmpty()) {
                return null;
            }
            return items.remove(0);
        }

        synchronized void close() {
            closed = true;
            notifyAll();
        }
    }
}
