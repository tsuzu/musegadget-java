package musegadget.tests;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import musegadget.MuseGadgetException;
import musegadget.ble.Credentials;
import musegadget.ble.Framing;
import musegadget.ble.Network;
import musegadget.ble.ProvisionFailed;
import musegadget.ble.Transport;
import musegadget.ble.Servers;
import musegadget.ble.Setup;
import musegadget.identity.Identity;
import musegadget.pairing.Options;
import musegadget.pairing.Pairing;
import musegadget.pairing.Session;
import musegadget.util.Codec;
import musegadget.wirejson.WireJson;

/**
 * Port of the Go ble tests (framing_test.go, setup_test.go). The
 * controller test drives a full setup flow against the pairing test
 * vectors, through the framing layer, exactly as a phone would.
 */
public final class BleTest {
    private BleTest() {
    }

    public static void runAll() throws Exception {
        encodeChunksGolden();
        assemblerRoundTripAndOrder();
        assemblerUnchunkedAndDisorder();
        encodeChunksTooMany();
        serversStubAndCallbackTransport();
        controllerFullSetupFlow();
        controllerBadRecordDisconnects();
        controllerBadHelloGetsPlaintextStatus();
    }

    // ---------------------------------------------------------- framing

    private static byte[] golden(String hex) {
        return Codec.hexDecode(hex);
    }

    private static void encodeChunksGolden() {
        byte[] msg = new byte[200];
        for (int i = 0; i < msg.length; i++) {
            msg[i] = (byte) i;
        }
        List<byte[]> chunks = Framing.encodeChunks(msg, 23);
        Check.eq(12, chunks.size(), "mtu23 chunk count");
        Check.eqBytes(golden("fe000c000102030405060708090a0b0c0d0e0f10"), chunks.get(0), "mtu23 chunk0");
        Check.eqBytes(golden("fe0b0cbbbcbdbebfc0c1c2c3c4c5c6c7"), chunks.get(11), "mtu23 chunk11");

        chunks = Framing.encodeChunks(msg, 100);
        Check.eq(3, chunks.size(), "mtu100 chunk count");
        Check.eqBytes(golden("fe0203bcbdbebfc0c1c2c3c4c5c6c7"), chunks.get(2), "mtu100 chunk2");

        List<byte[]> single = Framing.encodeChunks("hi".getBytes(StandardCharsets.UTF_8), 23);
        Check.eq(1, single.size(), "single chunk count");
        Check.eqBytes(golden("fe00016869"), single.get(0), "single chunk");
    }

    private static void assemblerRoundTripAndOrder() {
        byte[] unit = "abcdefgh".getBytes(StandardCharsets.UTF_8);
        byte[] msg = new byte[320];
        for (int i = 0; i < msg.length; i++) {
            msg[i] = unit[i % unit.length];
        }
        List<byte[]> chunks = Framing.encodeChunks(msg, 23);
        Framing.ChunkAssembler assembler = new Framing.ChunkAssembler();
        for (int i = 0; i < chunks.size(); i++) {
            byte[] got = assembler.feed(chunks.get(i));
            if (i < chunks.size() - 1) {
                Check.isNull(got, "chunk " + i + " completed early");
            } else {
                Check.eqBytes(msg, got, "final chunk message");
            }
        }
    }

    private static void assemblerUnchunkedAndDisorder() {
        Framing.ChunkAssembler assembler = new Framing.ChunkAssembler();
        // A packet not starting with 0xFE is a complete message.
        byte[] got = assembler.feed("error_pairing_invalid_hello".getBytes(StandardCharsets.UTF_8));
        Check.eq("error_pairing_invalid_hello",
                got != null ? new String(got, StandardCharsets.UTF_8) : null, "unchunked");
        // Out-of-order chunk discards the buffer.
        String message = "0123456789abcdefghijklmnopqrstuvwx"; // 34 bytes = 2 chunks at MTU 23
        List<byte[]> chunks = Framing.encodeChunks(message.getBytes(StandardCharsets.UTF_8), 23);
        Check.eq(2, chunks.size(), "disorder chunk count");
        Check.isNull(assembler.feed(chunks.get(1)), "chunk 1 first should not complete");
        Check.isNull(assembler.feed(chunks.get(0)), "chunk 0 after discard restarts");
        got = assembler.feed(chunks.get(1));
        Check.eq(message, got != null ? new String(got, StandardCharsets.UTF_8) : null,
                "restart assembly");
        // total == 0 is discarded.
        Check.isNull(assembler.feed(new byte[]{(byte) 0xFE, 0, 0, 1, 2}), "total 0 chunk");
    }

    private static void encodeChunksTooMany() {
        boolean threw = false;
        try {
            Framing.encodeChunks(new byte[Framing.MAX_CHUNKS * 17 + 1], 23);
        } catch (MuseGadgetException e) {
            threw = true;
        }
        Check.isTrue(threw, "expected an error for >255 chunks");
    }

    private static void serversStubAndCallbackTransport() {
        boolean threw = false;
        try {
            Servers.STUB_FACTORY.create("MuseGadget000001", packet -> {
            }, () -> {
            });
        } catch (MuseGadgetException e) {
            threw = e == Servers.ERR_UNAVAILABLE;
        }
        Check.isTrue(threw, "stub factory reports ERR_UNAVAILABLE");

        List<byte[]> sent = new ArrayList<>();
        List<Long> disconnects = new ArrayList<>();
        Servers.CallbackTransport transport = new Servers.CallbackTransport();
        transport.sendPacketFunc = sent::add;
        transport.disconnectFunc = disconnects::add;
        Check.eq(Servers.ASSUMED_MTU, transport.mtu(), "callback transport default mtu");
        transport.sendPackets(List.of(new byte[]{1}, new byte[]{2}));
        Check.eq(2, sent.size(), "callback transport forwards each packet");
        transport.disconnect(300);
        Check.eq(List.of(300L), disconnects, "callback transport disconnect delay");
    }

    // ---------------------------------------------------------- controller

    private static final class FakeTransport implements Transport {
        final List<byte[]> packets = new ArrayList<>();
        final List<Long> disconnects = new ArrayList<>();

        @Override
        public synchronized void sendPackets(List<byte[]> packets) {
            for (byte[] p : packets) {
                this.packets.add(Arrays.copyOf(p, p.length));
            }
        }

        @Override
        public int mtu() {
            return 512;
        }

        @Override
        public synchronized void disconnect(long delayMillis) {
            disconnects.add(delayMillis);
        }

        synchronized int disconnectCount() {
            return disconnects.size();
        }

        synchronized List<Long> disconnectSnapshot() {
            return new ArrayList<>(disconnects);
        }

        /** Reassembles everything the device has sent so far. */
        List<byte[]> drain(Framing.ChunkAssembler assembler) {
            List<byte[]> pending;
            synchronized (this) {
                pending = new ArrayList<>(packets);
                packets.clear();
            }
            List<byte[]> messages = new ArrayList<>();
            for (byte[] p : pending) {
                byte[] message = assembler.feed(p);
                if (message != null) {
                    messages.add(message);
                }
            }
            return messages;
        }
    }

    private static final class FakeNetwork implements Network {
        private final boolean online;

        FakeNetwork(boolean online) {
            this.online = online;
        }

        @Override
        public boolean isOnline() {
            return online;
        }

        @Override
        public Map<String, Object> currentConnectionEntry() {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("ssid", "Use current connection");
            entry.put("rssi", -40L);
            entry.put("secure", false);
            return entry;
        }
    }

    /** One row of testdata/link_pairing_v5.json (community_app_v5). */
    private static Map<String, Object> loadAppVector() throws Exception {
        List<Path> candidates = List.of(
                Path.of("testdata/link_pairing_v5.json"));
        byte[] data = null;
        for (Path candidate : candidates) {
            if (Files.exists(candidate)) {
                data = Files.readAllBytes(candidate);
                break;
            }
        }
        Check.notNull(data, "link_pairing_v5.json found");
        Map<String, Object> file = WireJson.decodeMap(data);
        for (Object raw : WireJson.asSlice(file.get("vectors"))) {
            Map<String, Object> vector = WireJson.asMap(raw);
            if (vector != null && "z0eNLGw5mczvD4a1F2ubSQ".equals(vector.get("session_id"))) {
                return vector;
            }
        }
        throw new AssertionError("community_app_v5 vector not found");
    }

    private static String field(Map<String, Object> vector, String key) {
        return WireJson.asString(vector.get(key));
    }

    // Record framing helpers are Pairing.recordNonce / Pairing.recordAAD,
    // as in the Go test's pairing.RecordNonce / pairing.RecordAAD.

    private static byte[] gcm(int mode, byte[] key, byte[] nonce, byte[] aad, byte[] input)
            throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
        cipher.updateAAD(aad);
        return cipher.doFinal(input);
    }

    /** The phone side of the pairing session, from the vector keys. */
    private static final class MobileSide {
        private final byte[] txKey;
        private final byte[] rxKey;
        private final String sessionID;
        long counter;

        MobileSide(Map<String, Object> vector) {
            this.txKey = Codec.hexDecode(field(vector, "mobile_tx_key_hex"));
            this.rxKey = Codec.hexDecode(field(vector, "mobile_rx_key_hex"));
            this.sessionID = field(vector, "session_id");
        }

        Map<String, Object> seal(String plaintext) throws Exception {
            long counter = this.counter++;
            byte[] sealed = gcm(Cipher.ENCRYPT_MODE, txKey, Pairing.recordNonce(0, counter),
                    Pairing.recordAAD(sessionID, 0, counter),
                    plaintext.getBytes(StandardCharsets.UTF_8));
            Map<String, Object> envelope = new LinkedHashMap<>();
            envelope.put("action", "pairing_encrypted");
            envelope.put("session_id", sessionID);
            envelope.put("counter", Long.toString(counter));
            envelope.put("ciphertext",
                    Codec.b64urlEncode(Arrays.copyOf(sealed, sealed.length - 16)));
            envelope.put("tag",
                    Codec.b64urlEncode(Arrays.copyOfRange(sealed, sealed.length - 16, sealed.length)));
            return envelope;
        }

        Map<String, Object> open(byte[] raw) throws Exception {
            Map<String, Object> envelope = WireJson.decodeMap(raw);
            Check.eq("pairing_encrypted", envelope.get("type"), "device record type");
            long counter = Long.parseLong(WireJson.asString(envelope.get("counter")));
            byte[] ct = Codec.b64urlDecode(WireJson.asString(envelope.get("ciphertext")));
            byte[] tag = Codec.b64urlDecode(WireJson.asString(envelope.get("tag")));
            byte[] sealed = new byte[ct.length + tag.length];
            System.arraycopy(ct, 0, sealed, 0, ct.length);
            System.arraycopy(tag, 0, sealed, ct.length, tag.length);
            byte[] plaintext = gcm(Cipher.DECRYPT_MODE, rxKey, Pairing.recordNonce(1, counter),
                    Pairing.recordAAD(sessionID, 1, counter), sealed);
            return WireJson.decodeMap(plaintext);
        }
    }

    private static final class Fixture {
        Setup.Controller controller;
        FakeTransport transport;
        Framing.ChunkAssembler assembler;
        final List<Credentials> provisioned = new ArrayList<>();
        volatile boolean completed;

        synchronized List<Credentials> provisionedCreds() {
            return new ArrayList<>(provisioned);
        }

        void send(byte[] message) {
            for (byte[] packet : Framing.encodeChunks(message, 512)) {
                controller.onWrite(packet);
            }
        }

        List<byte[]> waitMessages(int want) throws Exception {
            long deadline = System.currentTimeMillis() + 5000;
            List<byte[]> messages = new ArrayList<>();
            while (System.currentTimeMillis() < deadline) {
                messages.addAll(transport.drain(assembler));
                if (messages.size() >= want) {
                    return messages;
                }
                Thread.sleep(5);
            }
            throw new AssertionError("got " + messages.size() + " messages, want " + want);
        }
    }

    private static Fixture newFixture(Map<String, Object> vector, boolean online) throws Exception {
        KeyPair keyPair = Pairing.keyPairFromScalar(
                Codec.hexDecode(field(vector, "device_private_scalar_hex")));
        byte[] deviceNonce = Codec.b64urlDecode(field(vector, "device_nonce"));

        Options options = new Options();
        options.nodeId = field(vector, "node_id");
        options.deviceId = field(vector, "device_id");
        options.mac = field(vector, "mac");
        options.firmwareVersion = field(vector, "firmware_version");
        options.generateKey = () -> keyPair;
        options.randomBytes = n -> Arrays.copyOf(deviceNonce, deviceNonce.length);
        Session session = new Session(options);

        Fixture fixture = new Fixture();
        fixture.transport = new FakeTransport();
        fixture.assembler = new Framing.ChunkAssembler();
        Identity identity = new Identity(field(vector, "mac"));
        fixture.controller = new Setup.Controller(session, identity, "0.1.0",
                fixture.transport, new FakeNetwork(online),
                (creds, commit) -> {
                    synchronized (fixture) {
                        fixture.provisioned.add(creds);
                    }
                    if (!commit.apply(() -> true)) {
                        throw new ProvisionFailed("error_storage");
                    }
                },
                () -> fixture.completed = true);
        return fixture;
    }

    private static String helloJson(Map<String, Object> vector, int version) {
        return "{\"action\":\"pairing_client_hello\",\"version\":" + version
                + ",\"pairing_auth\":\"none\",\"pairing_policy\":\"confirm_app\",\"mobile_pub\":\""
                + field(vector, "mobile_pub") + "\",\"mobile_nonce\":\""
                + field(vector, "mobile_nonce") + "\"}";
    }

    private static void controllerFullSetupFlow() throws Exception {
        Map<String, Object> vector = loadAppVector();
        Fixture f = newFixture(vector, true);
        f.controller.start();
        try {
            MobileSide phone = new MobileSide(vector);

            // Plaintext sensitive action before pairing: bare status string back.
            f.send("{\"action\":\"provision_v2\"}".getBytes(StandardCharsets.UTF_8));
            List<byte[]> messages = f.waitMessages(1);
            Check.eq("error_encryption_required",
                    new String(messages.get(0), StandardCharsets.UTF_8), "plaintext provision reply");

            // device_info is public plaintext.
            f.send("{\"action\":\"get_device_info\"}".getBytes(StandardCharsets.UTF_8));
            messages = f.waitMessages(1);
            Map<String, Object> info = WireJson.decodeMap(messages.get(0));
            Check.eq("device_info", info.get("type"), "device_info type");
            Check.eq(field(vector, "node_id"), info.get("node_id"), "device_info node_id");
            Check.eq("confirm_app", info.get("pairing_policy"), "device_info pairing_policy");

            // Hello -> pairing_ready.
            f.send(helloJson(vector, 5).getBytes(StandardCharsets.UTF_8));
            messages = f.waitMessages(1);
            Map<String, Object> ready = WireJson.decodeMap(messages.get(0));
            Check.eq("pairing_ready", ready.get("type"), "pairing_ready type");
            Check.eq(field(vector, "session_id"), ready.get("session_id"), "pairing_ready session");

            // After hello, plaintext sensitive actions are ignored silently.
            f.send("{\"action\":\"wifi_scan\"}".getBytes(StandardCharsets.UTF_8));
            Thread.sleep(150);
            Check.eq(0, f.transport.drain(f.assembler).size(), "plaintext wifi_scan after hello");

            // Encrypted client_finished -> encrypted pairing_confirmed.
            Map<String, Object> finished = new LinkedHashMap<>();
            finished.put("action", "pairing_encrypted");
            finished.put("session_id", field(vector, "session_id"));
            finished.put("counter", "0");
            finished.put("ciphertext", field(vector, "client_finished_ciphertext"));
            finished.put("tag", field(vector, "client_finished_tag"));
            f.send(WireJson.marshal(finished));
            messages = f.waitMessages(1);
            Map<String, Object> status = phone.open(messages.get(0));
            Check.eq("status", status.get("type"), "confirmed record type");
            Check.eq("pairing_confirmed", status.get("status"), "confirmed status");
            phone.counter = 1; // client_finished consumed counter 0

            // Encrypted wifi_scan -> encrypted result with the current connection.
            f.send(WireJson.marshal(phone.seal("{\"action\":\"wifi_scan\"}")));
            messages = f.waitMessages(1);
            Map<String, Object> scan = phone.open(messages.get(0));
            Check.eq("wifi_scan_result", scan.get("type"), "scan type");
            List<Object> networks = WireJson.asSlice(scan.get("networks"));
            Check.notNull(networks, "scan networks");
            Check.eq(1, networks.size(), "scan network count");

            // Encrypted provision_v2 -> wifi_connecting, wifi_connected, auth_ok.
            String provision = "{\"action\":\"provision_v2\",\"ssid\":\"Home\",\"password\":\"pw\","
                    + "\"access_token\":\"at\",\"refresh_token\":\"rt\",\"token_type\":\"device\","
                    + "\"username\":\"u\"}";
            f.send(WireJson.marshal(phone.seal(provision)));
            messages = f.waitMessages(3);
            List<String> statuses = new ArrayList<>();
            for (byte[] raw : messages) {
                statuses.add(WireJson.asString(phone.open(raw).get("status")));
            }
            Check.eq(List.of("wifi_connecting", "wifi_connected", "auth_ok"), statuses,
                    "provision statuses");
            List<Credentials> provisioned = f.provisionedCreds();
            Check.eq(1, provisioned.size(), "provisioned count");
            Check.eq("at", provisioned.get(0).accessToken, "provisioned access token");
            long deadline = System.currentTimeMillis() + 2000;
            while (!f.completed && System.currentTimeMillis() < deadline) {
                Thread.sleep(5);
            }
            Check.isTrue(f.completed, "on_complete was called");
        } finally {
            f.controller.stop();
        }
    }

    private static void controllerBadRecordDisconnects() throws Exception {
        Map<String, Object> vector = loadAppVector();
        Fixture f = newFixture(vector, true);
        f.controller.start();
        try {
            f.send(helloJson(vector, 5).getBytes(StandardCharsets.UTF_8));
            f.waitMessages(1);

            Map<String, Object> bad = new LinkedHashMap<>();
            bad.put("action", "pairing_encrypted");
            bad.put("session_id", field(vector, "session_id"));
            bad.put("counter", "0");
            bad.put("ciphertext", "AAAA");
            bad.put("tag", "AAAAAAAAAAAAAAAAAAAAAA");
            f.send(WireJson.marshal(bad));
            // The failed decrypt clears the session; with plaintext blocked
            // after the hello, the reference suppresses the status and
            // simply drops the connection after 0.3s.
            long deadline = System.currentTimeMillis() + 3000;
            while (System.currentTimeMillis() < deadline && f.transport.disconnectCount() == 0) {
                Thread.sleep(5);
            }
            Check.eq(0, f.transport.drain(f.assembler).size(), "bad record got a reply");
            Check.eq(List.of(300L), f.transport.disconnectSnapshot(), "disconnects");
        } finally {
            f.controller.stop();
        }
    }

    private static void controllerBadHelloGetsPlaintextStatus() throws Exception {
        Map<String, Object> vector = loadAppVector();
        Fixture f = newFixture(vector, true);
        f.controller.start();
        try {
            f.send(helloJson(vector, 4).getBytes(StandardCharsets.UTF_8));
            List<byte[]> messages = f.waitMessages(1);
            Check.eq("error_pairing_invalid_hello",
                    new String(messages.get(0), StandardCharsets.UTF_8), "bad hello reply");
        } finally {
            f.controller.stop();
        }
    }
}
