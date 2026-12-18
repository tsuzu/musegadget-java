package musegadget.service;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.channels.ServerSocketChannel;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import musegadget.MuseGadgetException;
import musegadget.config.Config;
import musegadget.executor.Executor;
import musegadget.identity.Identity;
import musegadget.linkclient.DeviceDescription;
import musegadget.linkclient.Outcome;
import musegadget.linkclient.RunCommandFunc;
import musegadget.linkclient.Session;
import musegadget.museapi.MuseApi;
import musegadget.wirejson.WireJson;

/**
 * The reconnecting supervisor that keeps a link session to the paired
 * Muse, rotates the device token, and serves the local message socket;
 * port of musegadget.service / Go service/service.go (+ socket.go).
 * Pairing orchestration lives in {@link PairFlow}, the network check in
 * {@link NetworkCheck}.
 *
 * <p>Go's {@code Run(ctx)} becomes {@link #run()}: it blocks until
 * {@link #stop()} is called or a session ends with Outcome.STOPPED.
 */
public class Service {
    public static final String DEFAULT_NOISE_HOST = "hatch.metaaivm.com";
    public static final double BACKOFF_BASE_S = 2.0;
    public static final double BACKOFF_MAX_S = 60.0;
    public static final double AUTH_BACKOFF_MIN_S = 15.0;
    public static final double HEALTHY_SESSION_S = 30.0;
    public static final double UNPAIRED_POLL_S = 30.0;
    public static final long TOKEN_REFRESH_AGE_S = 3 * 3600;
    public static final double TOKEN_RETRY_S = 300.0;

    private static final Pattern SESSION_ID_RE = Pattern.compile("^[A-Za-z0-9-]{1,64}$");

    // Go Service struct fields.
    public Identity identity;
    public Executor executor;
    public String sdkToken;
    /** Defaults to the hostname. */
    public String displayName;
    /** Defaults to Config.stateDir(). */
    public String stateDir;
    /** Builds a session for one VM; null uses the linkclient Session. */
    public SessionFactory sessionFactory;
    /** Supplies wall-clock time for token ages; null uses Instant.now. */
    public Supplier<Instant> now;

    public Instant lastRefreshAttempt;
    private java.util.concurrent.Semaphore invokeSlots;
    private boolean sdkTokenChangeWarned;

    /** The invoke semaphore shared across sessions (Go: invokeSlots). */
    java.util.concurrent.Semaphore slots() {
        if (invokeSlots == null) {
            invokeSlots = new java.util.concurrent.Semaphore(
                    musegadget.linkclient.LinkClient.MAX_CONCURRENT_INVOKES, true);
        }
        return invokeSlots;
    }
    private volatile Session current;
    private volatile VoiceSession currentVoice;
    /** Serializes pairing load/refresh so the control loop and a voice
     * session cannot rotate (and revoke) each other's refresh token. */
    private final Object pairingLock = new Object();
    private final CountDownLatch stopLatch = new CountDownLatch(1);

    /**
     * A live, unregistered voice session (app id {@code hatch-web}) plus
     * the thread running it. Close it after the call ends; closing is
     * idempotent and waits briefly for the session thread.
     */
    public static final class VoiceSession implements AutoCloseable {
        public final Session session;
        public final String deviceId;
        private volatile Thread thread;
        private volatile Outcome outcome;
        private volatile RuntimeException failure;

        private VoiceSession(Session session, String deviceId) {
            this.session = session;
            this.deviceId = deviceId;
        }

        /** How the session ended, or null while it is still running. */
        public Outcome outcome() {
            return outcome;
        }

        /** The failure that ended the session thread, if any. */
        public RuntimeException failure() {
            return failure;
        }

        @Override
        public void close() {
            try {
                session.close();
            } catch (RuntimeException ignored) {
            }
            Thread t = thread;
            if (t != null && t != Thread.currentThread()) {
                try {
                    t.join(5_000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    /** Builds a session for one VM (Go: Service.SessionFactory). */
    @FunctionalInterface
    public interface SessionFactory {
        Session create(String noiseHost, String vmId, String vmAuthToken,
                       DeviceDescription device, RunCommandFunc runCommand);
    }

    public Service() {
    }

    public Service(Identity identity, Executor executor, String sdkToken) {
        this.identity = identity;
        this.executor = executor;
        this.sdkToken = sdkToken == null ? "" : sdkToken;
    }

    static void log(String message) {
        System.err.println("musegadget: " + message);
    }

    String stateDir() {
        return stateDir != null && !stateDir.isEmpty() ? stateDir : Config.stateDir();
    }

    String displayName() {
        if (displayName != null && !displayName.isEmpty()) {
            return displayName;
        }
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            return "";
        }
    }

    Instant now() {
        return now != null ? now.get() : Instant.now();
    }

    /** Requests shutdown of {@link #run()} and closes the live session. */
    public void stop() {
        stopLatch.countDown();
        Session session = current;
        if (session != null) {
            try {
                session.close();
            } catch (RuntimeException ignored) {
            }
        }
        VoiceSession voice = currentVoice;
        if (voice != null) {
            voice.close();
        }
    }

    /** Sleep that returns false when stop() was called. */
    boolean sleep(Duration delay) {
        try {
            return !stopLatch.await(delay.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    static String strValue(Map<String, Object> m, String key) {
        String value = WireJson.asString(m.get(key));
        return value == null ? "" : value;
    }

    static long intValue(Map<String, Object> m, String key) {
        Long value = WireJson.asInt64(m.get(key));
        return value == null ? 0 : value;
    }

    /** Builds the device description registered with each session. */
    public DeviceDescription describe() {
        Map<String, Object> specs = executor.specs(identity.nodeID(), displayName(), Executor.VERSION);
        return new DeviceDescription(identity.nodeID(), displayName(), Executor.VERSION, specs);
    }

    /** Returns the running session, if any. */
    public Session currentSession() {
        return current;
    }

    /**
     * Opens the separate, unregistered session a realtime voice call
     * rides on, mirroring the reference client: app id {@code hatch-web},
     * device registration skipped (so the registered control session and
     * its commands stay up), no device commands advertised, display name
     * {@code "Muse voice"}. Blocks until the Noise transport is ready.
     * The caller owns the returned handle and must close it after the
     * call; only one voice session is tracked for {@link #stop()}.
     */
    public VoiceSession openVoiceSession() {
        if (identity == null) {
            throw new MuseGadgetException("voice session: no device identity");
        }
        MuseApi.VM vm;
        String noiseHost;
        synchronized (pairingLock) {
            Map<String, Object> pairing = loadPairing();
            if (pairing == null) {
                throw new MuseGadgetException(
                        "voice session: not paired; run `musegadget pair` to set up");
            }
            warnIfSDKTokenChanged(pairing);
            pairing = maybeRefresh(pairing, false);
            if (pairing == null) {
                throw new MuseGadgetException(
                        "voice session: device token refresh failed; pairing may be revoked");
            }
            String api = MuseApi.apiRoot(strValue(pairing, "api_url_v2"));
            MuseApi.FetchResult fetched =
                    MuseApi.fetchVMsWithStatus(strValue(pairing, "access_token"), api);
            Integer status = fetched.status();
            if (status != null && status == 401) {
                pairing = maybeRefresh(pairing, true);
                if (pairing == null) {
                    throw new MuseGadgetException(
                            "voice session: device token rejected and refresh failed");
                }
                fetched = MuseApi.fetchVMsWithStatus(
                        strValue(pairing, "access_token"), api);
                status = fetched.status();
            }
            if (fetched.vms() == null) {
                throw new MuseGadgetException("voice session: could not fetch VMs"
                        + (status != null ? " (HTTP " + status + ")" : ""));
            }
            vm = pickVM(fetched.vms());
            if (vm == null) {
                throw new MuseGadgetException("voice session: no Muse VM available");
            }
            noiseHost = strValue(pairing, "noise_host");
            if (noiseHost.isEmpty()) {
                noiseHost = DEFAULT_NOISE_HOST;
            }
        }
        String vmId = vm.id != null && !vm.id.isEmpty() ? vm.id : vm.name;
        DeviceDescription device = new DeviceDescription(
                identity.nodeID(), "Muse voice", Executor.VERSION,
                new LinkedHashMap<String, Object>());
        RunCommandFunc unsupported = (name, params, timeoutMs) -> {
            Map<String, Object> reply = new LinkedHashMap<>();
            reply.put("ok", false);
            reply.put("error", "device commands are not available on the voice session");
            return reply;
        };
        Session session = new Session(noiseHost, vmId, vm.authToken, device, unsupported,
                new Session.Options()
                        .appId("hatch-web")
                        .registerDevice(false)
                        .invokeSlots(slots()));
        VoiceSession handle = new VoiceSession(session, identity.nodeID());
        currentVoice = handle;
        Thread thread = new Thread(() -> {
            try {
                handle.outcome = session.run();
            } catch (RuntimeException e) {
                handle.failure = e;
            }
        }, "musegadget-voice-session");
        thread.setDaemon(true);
        handle.thread = thread;
        thread.start();
        try {
            session.waitTransportReady(35_000);
        } catch (RuntimeException e) {
            handle.close();
            if (currentVoice == handle) {
                currentVoice = null;
            }
            throw e;
        }
        return handle;
    }

    /**
     * Supervises sessions until stop() is called. It also serves the
     * local message socket; a socket that cannot be bound fails the
     * run, as in the reference.
     */
    public void run() throws IOException {
        int gid = executor != null ? executor.account.gid : -1;
        ServerSocketChannel listener = LocalSocket.serveLocalSocket(Config.socketPath(), gid);
        Thread acceptThread = new Thread(() -> LocalSocket.acceptLocal(listener, this::handleLocalMessage));
        acceptThread.setDaemon(true);
        acceptThread.start();
        try {
            runLoop();
        } finally {
            try {
                listener.close();
            } catch (IOException ignored) {
            }
        }
    }

    private void runLoop() {
        Backoff backoff = new Backoff();
        boolean tokenRejected = false;
        while (stopLatch.getCount() > 0) {
            Map<String, Object> pairing = loadPairing();
            if (pairing == null) {
                log("not paired; run `musegadget pair` to set up");
                if (!sleep(Duration.ofSeconds((long) UNPAIRED_POLL_S))) {
                    return;
                }
                continue;
            }
            warnIfSDKTokenChanged(pairing);
            pairing = maybeRefresh(pairing, false);
            if (pairing == null) {
                if (!sleep(Duration.ofSeconds((long) TOKEN_RETRY_S))) {
                    return;
                }
                continue;
            }
            String api = MuseApi.apiRoot(strValue(pairing, "api_url_v2"));
            MuseApi.FetchResult fetched =
                    MuseApi.fetchVMsWithStatus(strValue(pairing, "access_token"), api);
            Integer status = fetched.status();
            if (status != null && status == 401) {
                log("device token rejected by the API; refreshing");
                if (maybeRefresh(pairing, true) == null) {
                    if (!sleep(Duration.ofSeconds((long) TOKEN_RETRY_S))) {
                        return;
                    }
                } else if (tokenRejected) {
                    // Allow one immediate retry with the first refreshed
                    // token; repeated rejection must not spin through
                    // successful refreshes.
                    backoff.floor = AUTH_BACKOFF_MIN_S;
                    if (!sleep(backoff.nextDelay())) {
                        return;
                    }
                }
                tokenRejected = true;
                continue;
            }
            tokenRejected = false;
            MuseApi.VM vm = pickVM(fetched.vms());
            if (vm == null) {
                if (!sleep(backoff.nextDelay())) {
                    return;
                }
                continue;
            }
            SessionOutcome ran = runSession(vm, pairing);
            if (ran.outcome() == Outcome.STOPPED) {
                return;
            }
            if (ran.outcome() == Outcome.UNPAIRED) {
                Config.deleteJSON(Config.PAIRING_FILE, stateDir());
                log("pairing removed; run `musegadget pair` to set up again");
                continue;
            }
            if (ran.lasted().compareTo(Duration.ofSeconds((long) HEALTHY_SESSION_S)) >= 0) {
                backoff.reset();
            }
            if (ran.outcome() == Outcome.AUTH_REJECTED || ran.outcome() == Outcome.FORBIDDEN) {
                backoff.floor = AUTH_BACKOFF_MIN_S;
            }
            Duration delay = backoff.nextDelay();
            log("reconnecting in " + Math.round(delay.toMillis() / 1000.0) + "s");
            if (!sleep(delay)) {
                return;
            }
        }
    }

    private Map<String, Object> loadPairing() {
        try {
            return Config.loadJSON(Config.PAIRING_FILE, stateDir());
        } catch (RuntimeException e) {
            // Go: a load error other than permission surfaces as an error
            // from Run; Config.loadJSON signals it by exception here.
            throw e;
        }
    }

    /** Default first, else the first VM, else null (Go: pickVM). */
    public static MuseApi.VM pickVM(List<MuseApi.VM> vms) {
        if (vms != null) {
            for (MuseApi.VM vm : vms) {
                if (vm.isDefault) {
                    return vm;
                }
            }
            if (!vms.isEmpty()) {
                return vms.get(0);
            }
        }
        return null;
    }

    private record SessionOutcome(Outcome outcome, Duration lasted) {
    }

    private SessionOutcome runSession(MuseApi.VM vm, Map<String, Object> pairing) {
        DeviceDescription device;
        try {
            device = describe();
        } catch (RuntimeException e) {
            log("session failed: " + e.getMessage());
            return new SessionOutcome(Outcome.CLOSED, Duration.ZERO);
        }
        SessionFactory factory = sessionFactory != null ? sessionFactory
                : (noiseHost, vmId, token, dev, runCommand) ->
                        new Session(noiseHost, vmId, token, dev, runCommand,
                                new Session.Options().invokeSlots(slots()));
        String noiseHost = strValue(pairing, "noise_host");
        if (noiseHost.isEmpty()) {
            noiseHost = DEFAULT_NOISE_HOST;
        }
        String vmId = vm.id != null && !vm.id.isEmpty() ? vm.id : vm.name;
        Session session;
        try {
            session = factory.create(noiseHost, vmId, vm.authToken, device, executor::run);
        } catch (RuntimeException e) {
            log("session failed: " + e.getMessage());
            return new SessionOutcome(Outcome.CLOSED, Duration.ZERO);
        }
        String name = vm.name != null && !vm.name.isEmpty() ? vm.name : vm.id;
        log("connecting to " + name);
        Instant started = Instant.now();
        current = session;
        Outcome outcome;
        try {
            outcome = session.run();
            if (outcome == null) {
                outcome = Outcome.CLOSED;
            }
        } catch (RuntimeException e) {
            outcome = Outcome.CLOSED;
            if (stopLatch.getCount() == 0) {
                outcome = Outcome.STOPPED;
            } else {
                log("session failed: " + e.getMessage());
            }
        } finally {
            current = null;
        }
        if (stopLatch.getCount() == 0) {
            outcome = Outcome.STOPPED;
        }
        Duration lasted = Duration.ZERO;
        Instant registeredAt = safeRegisteredAt(session);
        if (registeredAt != null) {
            lasted = Duration.between(registeredAt, Instant.now());
        }
        log("session ended: " + outcomeName(outcome) + " after "
                + Math.round(Duration.between(started, Instant.now()).toMillis() / 1000.0) + "s");
        return new SessionOutcome(outcome, lasted);
    }

    private static Instant safeRegisteredAt(Session session) {
        try {
            return session.registeredAt();
        } catch (RuntimeException e) {
            return null;
        }
    }

    static String outcomeName(Outcome outcome) {
        // Go logs the Outcome's string value (closed, auth_rejected, ...),
        // which is Outcome.toString() in the Java linkclient.
        return outcome.toString();
    }

    void warnIfSDKTokenChanged(Map<String, Object> pairing) {
        if (sdkTokenChangeWarned || !pairing.containsKey("sdk_token_hint")
                || pairing.get("sdk_token_hint") == null) {
            return;
        }
        String pairedHint = WireJson.asString(pairing.get("sdk_token_hint"));
        if (pairedHint == null) {
            pairedHint = "";
        }
        if (!pairedHint.equals(Config.sdkTokenHint(sdkToken == null ? "" : sdkToken))) {
            sdkTokenChangeWarned = true;
            log("paired with SDK token " + pairedHint
                    + ", not this one; run `musegadget pair --force` to use it");
        }
    }

    /**
     * Rotates the tokens when due, returning the record to use, or null
     * when the current token should not be used yet. The pairing file
     * is removed when the pairing itself has been revoked.
     * (Go: maybeRefresh.)
     */
    public Map<String, Object> maybeRefresh(Map<String, Object> pairing, boolean force) {
        synchronized (pairingLock) {
            return maybeRefreshLocked(pairing, force);
        }
    }

    private Map<String, Object> maybeRefreshLocked(Map<String, Object> pairing, boolean force) {
        // Another path (control loop vs. voice session) may have rotated
        // the tokens since this record was loaded; refreshing with the
        // stale refresh token could revoke the live pairing.
        try {
            Map<String, Object> latest = loadPairing();
            if (latest != null
                    && intValue(latest, "access_token_saved_at")
                            > intValue(pairing, "access_token_saved_at")) {
                pairing = latest;
                force = false;
            }
        } catch (RuntimeException ignored) {
            // Keep the caller's record; the refresh below surfaces errors.
        }
        long age = now().getEpochSecond() - intValue(pairing, "access_token_saved_at");
        if (!force && age < TOKEN_REFRESH_AGE_S) {
            return pairing;
        }
        if (!force && lastRefreshAttempt != null
                && Duration.between(lastRefreshAttempt, Instant.now())
                        .compareTo(Duration.ofSeconds((long) TOKEN_RETRY_S)) < 0) {
            return pairing;
        }
        lastRefreshAttempt = Instant.now();
        MuseApi.RefreshResult refreshed = MuseApi.refreshDeviceToken(
                strValue(pairing, "refresh_token"), identity.nodeID(),
                MuseApi.apiRoot(strValue(pairing, "api_url_v2")), sdkToken == null ? "" : sdkToken);
        Map<String, Object> tokens = refreshed.tokens();
        if (tokens != null) {
            Map<String, Object> merged = new LinkedHashMap<>(pairing);
            merged.put("access_token", tokens.get("access_token"));
            merged.put("refresh_token", tokens.get("refresh_token"));
            merged.put("access_token_saved_at", now().getEpochSecond());
            try {
                Config.saveJSON(Config.PAIRING_FILE, merged, stateDir());
            } catch (RuntimeException e) {
                log("could not save rotated token: " + e.getMessage());
            }
            log("device token rotated");
            return merged;
        }
        Integer status = refreshed.status();
        if (status != null && status == 401) {
            Config.deleteJSON(Config.PAIRING_FILE, stateDir());
            log("pairing revoked; run `musegadget pair` to set up again");
            return null;
        }
        // Transient failure: keep using the current token while it still
        // works, except on a forced refresh after a 401.
        if (force) {
            return null;
        }
        return pairing;
    }

    // ---------------------------------------------------------- local socket

    /**
     * Validates one local-socket request and forwards it to the current
     * session (the reference's _send_local; Go: handleLocalMessage).
     */
    public Map<String, Object> handleLocalMessage(Map<String, Object> request) {
        String message = WireJson.asString(request.get("message"));
        if (message == null || message.isEmpty()) {
            return LocalSocket.errorReply("expected {\"message\": \"...\"}");
        }
        String sessionID = "";
        if (request.containsKey("session_id") && request.get("session_id") != null) {
            String text = WireJson.asString(request.get("session_id"));
            if (text == null || !SESSION_ID_RE.matcher(text).matches()) {
                return LocalSocket.errorReply("session_id must be letters, digits and dashes");
            }
            sessionID = text;
        }
        byte[] imageData = null;
        String imageMime = null;
        String imageName = null;
        if (request.containsKey("image") && request.get("image") != null) {
            Map<String, Object> obj = WireJson.asMap(request.get("image"));
            if (obj == null || obj.size() != 3) {
                return LocalSocket.errorReply("image must be {mime_type, data_base64, filename}");
            }
            String mimeType = WireJson.asString(obj.get("mime_type"));
            String dataB64 = WireJson.asString(obj.get("data_base64"));
            String filename = WireJson.asString(obj.get("filename"));
            if (mimeType == null || dataB64 == null || filename == null) {
                return LocalSocket.errorReply("image must be {mime_type, data_base64, filename}");
            }
            byte[] data;
            try {
                data = Base64.getDecoder().decode(dataB64);
            } catch (IllegalArgumentException e) {
                return LocalSocket.errorReply("image data_base64 is not valid base64");
            }
            try {
                musegadget.linkclient.LinkClient.checkImage(data, mimeType);
            } catch (RuntimeException e) {
                return LocalSocket.errorReply(e.getMessage());
            }
            imageData = data;
            imageMime = mimeType;
            imageName = filename;
        }
        Session session = currentSession();
        if (session == null || safeRegisteredAt(session) == null) {
            return LocalSocket.errorReply("not connected to the Muse");
        }
        try {
            if (imageData != null) {
                session.sendImage(imageData, imageMime, sessionID, "", imageName, "");
            } else {
                session.sendChat(message, sessionID, "");
            }
        } catch (RuntimeException e) {
            return LocalSocket.errorReply(String.valueOf(e.getMessage()));
        }
        Map<String, Object> reply = new LinkedHashMap<>();
        reply.put("ok", true);
        return reply;
    }
}
