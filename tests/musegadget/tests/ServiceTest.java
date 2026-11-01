package musegadget.tests;

import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import musegadget.MuseGadgetException;
import musegadget.config.Config;
import musegadget.executor.Account;
import musegadget.executor.Executor;
import musegadget.identity.Identity;
import musegadget.museapi.MuseApi;
import musegadget.service.Backoff;
import musegadget.service.LocalImage;
import musegadget.service.LocalSocket;
import musegadget.service.NetworkCheck;
import musegadget.service.PairFlow;
import musegadget.service.Service;

/**
 * Port of the Go service tests that are reproducible in memory:
 * Backoff, VM selection, token-refresh decisions, the local socket,
 * pairing pre-checks, and the nmcli unescaping. The full supervisor
 * end-to-end test needs a Noise/WebSocket fake VM, which belongs to
 * the linkclient package's own tests.
 */
public final class ServiceTest {
    private ServiceTest() {
    }

    public static void runAll() throws Exception {
        backoff();
        pickVM();
        maybeRefreshNotDue();
        maybeRefreshRetryGate();
        localSocketRoundTrip();
        pairAlreadyPairedAndInvalidToken();
        unescapeNMCLI();
    }

    private static Identity testIdentity() {
        return new Identity("02:11:22:33:44:55");
    }

    private static void backoff() {
        Backoff backoff = new Backoff();
        long[] want = {2, 4, 8, 16, 32, 60, 60};
        for (int i = 0; i < want.length; i++) {
            Check.eq(Duration.ofSeconds(want[i]), backoff.nextDelay(), "delay " + i);
        }
        backoff.floor = Service.AUTH_BACKOFF_MIN_S;
        Check.eq(Duration.ofSeconds(60), backoff.nextDelay(), "capped delay");
        backoff.reset();
        backoff.floor = Service.AUTH_BACKOFF_MIN_S;
        Check.eq(Duration.ofSeconds(15), backoff.nextDelay(), "floored delay");
        backoff.reset();
        Check.eq(Duration.ofSeconds(2), backoff.nextDelay(), "reset delay");
    }

    private static MuseApi.VM vm(String id, boolean isDefault) {
        return new MuseApi.VM("wss://x", "t", id, id, isDefault);
    }

    private static void pickVM() {
        Check.isNull(Service.pickVM(List.of()), "no vms");
        Check.isNull(Service.pickVM(null), "null vms");
        MuseApi.VM a = vm("a", false);
        MuseApi.VM b = vm("b", true);
        Check.eq(b, Service.pickVM(List.of(a, b)), "default preferred");
        Check.eq(a, Service.pickVM(List.of(a, vm("c", false))), "first otherwise");
    }

    private static Service testService(Path stateDir, Instant now) {
        Account account = new Account("tester", 1000, 1000, stateDir.toString(), List.of());
        Service service = new Service(testIdentity(), new Executor(account, List.of()), "");
        service.stateDir = stateDir.toString();
        service.displayName = "testbox";
        service.now = () -> now;
        return service;
    }

    private static Map<String, Object> pairingRecord(Instant savedAt) {
        Map<String, Object> pairing = new LinkedHashMap<>();
        pairing.put("access_token", "at");
        pairing.put("refresh_token", "rt");
        pairing.put("access_token_saved_at", savedAt.getEpochSecond());
        return pairing;
    }

    private static void maybeRefreshNotDue() throws Exception {
        Path dir = Files.createTempDirectory("mg-state");
        Instant now = Instant.ofEpochSecond(1_700_000_000L);
        Service service = testService(dir, now);
        Map<String, Object> pairing = pairingRecord(now.minusSeconds(60));
        // Fresh token: returned untouched, no API call is made.
        Check.eq(pairing, service.maybeRefresh(pairing, false), "fresh token kept");
    }

    private static void maybeRefreshRetryGate() throws Exception {
        Path dir = Files.createTempDirectory("mg-state");
        Instant now = Instant.ofEpochSecond(1_700_000_000L);
        Service service = testService(dir, now);
        Map<String, Object> pairing = pairingRecord(now.minusSeconds(Service.TOKEN_REFRESH_AGE_S + 60));
        // A refresh was just attempted (real clock gate): the current
        // pairing is kept without another API call.
        service.lastRefreshAttempt = Instant.now();
        Check.eq(pairing, service.maybeRefresh(pairing, false), "retry gate keeps pairing");
    }

    private static void localSocketRoundTrip() throws Exception {
        Path dir = Files.createTempDirectory("mg-sock");
        String path = dir.resolve("musegadget.sock").toString();
        Service service = testService(dir, Instant.now());
        ServerSocketChannel listener = LocalSocket.serveLocalSocket(path, -1);
        Thread accept = new Thread(() -> LocalSocket.acceptLocal(listener, service::handleLocalMessage));
        accept.setDaemon(true);
        accept.start();
        try {
            Check.eq(PosixFilePermissions.fromString("rw-rw----"),
                    Files.getPosixFilePermissions(Path.of(path)), "socket mode 0660");
            // No session is running: the service's own error comes back.
            expectSendError(path, "hello", "", null, "not connected to the Muse");
            // Validation errors surface verbatim.
            expectSendError(path, "hello", "bad session!", null,
                    "session_id must be letters, digits and dashes");
            expectSendError(path, "hello", "",
                    new LocalImage("image/bmp", new byte[]{1, 2, 3}, "x.bmp"),
                    "images must be JPEG, PNG, GIF or WebP");
            // A service that is not there at all.
            String absent = dir.resolve("absent.sock").toString();
            try {
                LocalSocket.sendLocalMessage(absent, "hello", "", null);
                throw new AssertionError("absent service accepted");
            } catch (MuseGadgetException e) {
                Check.isTrue(e.getMessage().contains("no response from the running musegadget service"),
                        "absent message: " + e.getMessage());
            }
        } finally {
            listener.close();
        }
    }

    private static void expectSendError(String path, String message, String sessionID,
                                        LocalImage image, String want) {
        try {
            LocalSocket.sendLocalMessage(path, message, sessionID, image);
            throw new AssertionError("send unexpectedly succeeded, wanted: " + want);
        } catch (MuseGadgetException e) {
            Check.eq(want, e.getMessage(), "send error");
        }
    }

    private static void pairAlreadyPairedAndInvalidToken() throws Exception {
        Path dir = Files.createTempDirectory("mg-pair");
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("access_token", "x");
        Config.saveJSON(Config.PAIRING_FILE, record, dir.toString());

        PairFlow.Options options = new PairFlow.Options();
        options.identity = testIdentity();
        options.stateDir = dir.toString();
        Check.eq(PairFlow.PairOutcome.ALREADY_PAIRED, PairFlow.pair(options), "already paired");

        options.force = true;
        options.sdkToken = "bogus";
        Check.eq(PairFlow.PairOutcome.INVALID_SDK_TOKEN, PairFlow.pair(options), "invalid token");

        // No BLE backend in this build: the stub factory's error surfaces.
        Path empty = Files.createTempDirectory("mg-pair-empty");
        PairFlow.Options stubOptions = new PairFlow.Options();
        stubOptions.identity = testIdentity();
        stubOptions.stateDir = empty.toString();
        boolean threw = false;
        try {
            PairFlow.pair(stubOptions);
        } catch (MuseGadgetException e) {
            threw = true;
        }
        Check.isTrue(threw, "stub factory error surfaces");
    }

    private static void unescapeNMCLI() {
        Check.eq("a:b", NetworkCheck.unescapeNMCLI("a\\:b"), "escaped colon");
        Check.eq("a\\b", NetworkCheck.unescapeNMCLI("a\\\\b"), "escaped backslash");
        Check.eq("A", NetworkCheck.unescapeNMCLI("\\x41"), "hex escape");
        Check.eq("plain", NetworkCheck.unescapeNMCLI("plain"), "plain");
    }
}
