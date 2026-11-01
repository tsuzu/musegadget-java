package musegadget.museapi;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import musegadget.wirejson.JNum;
import musegadget.wirejson.WireJson;

/**
 * Client for the Muse device API: leased VM lookup and device token
 * rotation; mirrors {@code musegadget.muse_api} (Go: museapi/museapi.go).
 *
 * <p>HTTP goes through {@link #httpClient}, which tests may replace (the
 * Go port's {@code HTTPClient} variable).
 */
public final class MuseApi {
    private MuseApi() {
    }

    public static final String API_BASE = "https://api.muse.ai";
    public static final String FETCH_PATH = "/fetch_vms";
    public static final String REFRESH_PATH = "/device_token/refresh";

    /** Mirrors musegadget.Version in the Go port (the reference's __version__). */
    public static final String VERSION = "0.1.0";

    private static final Duration TIMEOUT = Duration.ofSeconds(15);

    /** Performs API requests; tests may replace it. */
    public static volatile HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(TIMEOUT)
            .build();

    /** Replaces the HTTP client used for API requests (test hook). */
    public static void setHttpClient(HttpClient client) {
        httpClient = client;
    }

    /**
     * Returns the URL API paths are appended to: {@code apiUrlV2}, or the
     * Muse API. api_url (v1) is ignored, as in the reference.
     */
    public static String apiRoot(String apiUrlV2) {
        if (apiUrlV2 == null || apiUrlV2.isEmpty()) {
            apiUrlV2 = API_BASE;
        }
        int end = apiUrlV2.length();
        while (end > 0 && apiUrlV2.charAt(end - 1) == '/') {
            end--;
        }
        return apiUrlV2.substring(0, end);
    }

    /**
     * Mirrors the reference's User-Agent, with the Java runtime in place of
     * the Python/Go one: {@code "musegadget/<version> (<details>) Java/<version>"}.
     */
    public static String userAgent() {
        List<String> details = new ArrayList<>();
        try {
            byte[] raw = Files.readAllBytes(Path.of("/proc/device-tree/model"));
            String model = new String(raw, StandardCharsets.UTF_8).replace("\0", "").trim();
            if (!model.isEmpty()) {
                details.add(model);
            }
        } catch (IOException | RuntimeException e) {
            // No device-tree model on this platform; details just omit it.
        }
        String system = System.getProperty("os.name", "");
        String machine = System.getProperty("os.arch", "");
        details.add((system + " " + machine).trim());
        return "musegadget/" + VERSION + " (" + String.join("; ", details)
                + ") Java/" + Runtime.version();
    }

    /** One leased VM entry from fetch_vms. Fields are mutable, as in the Go struct. */
    public static final class VM {
        /** vm_ws_url, falling back to vm_url. */
        public String url;
        public String authToken;
        public String name;
        public String id;
        public boolean isDefault;

        public VM() {
        }

        public VM(String url, String authToken, String name, String id, boolean isDefault) {
            this.url = url;
            this.authToken = authToken;
            this.name = name;
            this.id = id;
            this.isDefault = isDefault;
        }

        @Override
        public String toString() {
            return "VM{url=" + url + ", name=" + name + ", id=" + id
                    + ", isDefault=" + isDefault + "}";
        }
    }

    /**
     * Result of {@link #fetchVMsWithStatus}: the VMs (null on failure) and
     * the HTTP status, or a null status when no HTTP response arrived
     * (transport failure, worth retrying). Mirrors Go's
     * {@code ([]VM, *int)} return.
     */
    public static class VMsResult {
        public final List<VM> vms;
        public final Integer status;

        public VMsResult(List<VM> vms, Integer status) {
            this.vms = vms;
            this.status = status;
        }

        public List<VM> vms() {
            return vms;
        }

        public Integer status() {
            return status;
        }
    }

    /** {@link VMsResult} under the name the service layer uses. */
    public static final class FetchResult extends VMsResult {
        public FetchResult(List<VM> vms, Integer status) {
            super(vms, status);
        }
    }

    /**
     * Result of {@link #refreshDeviceToken}: the rotated token pair (null
     * on failure) and the HTTP status that ended the attempt, or null for
     * a transport failure. Mirrors Go's {@code (map, *int)} return.
     */
    public static final class RefreshResult {
        public final Map<String, Object> pairing;
        public final Integer status;

        public RefreshResult(Map<String, Object> pairing, Integer status) {
            this.pairing = pairing;
            this.status = status;
        }

        public Map<String, Object> pairing() {
            return pairing;
        }

        /** The rotated token pair (alias of {@link #pairing}). */
        public Map<String, Object> tokens() {
            return pairing;
        }

        public Integer status() {
            return status;
        }
    }

    /**
     * Returns the leased VMs for the device token, plus the HTTP status if
     * one arrived (null status = transport failure, worth retrying). A 401
     * means the device token was rejected.
     */
    public static FetchResult fetchVMsWithStatus(String accessToken, String root) {
        if (root == null || root.isEmpty()) {
            root = apiRoot("");
        }
        HttpRequest request;
        try {
            request = HttpRequest.newBuilder(URI.create(root + FETCH_PATH))
                    .timeout(TIMEOUT)
                    .header("Authorization", "Bearer " + accessToken)
                    .header("X-API-Version", "1.0.0")
                    .header("User-Agent", userAgent())
                    .GET()
                    .build();
        } catch (RuntimeException e) {
            return new FetchResult(null, null);
        }
        HttpResponse<byte[]> response;
        try {
            response = httpClient.send(request, HttpResponse.BodyHandlers.ofByteArray());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new FetchResult(null, null);
        } catch (IOException | RuntimeException e) {
            return new FetchResult(null, null);
        }
        int status = response.statusCode();
        if (status < 200 || status >= 300) {
            return new FetchResult(null, status);
        }
        Object decoded;
        try {
            decoded = WireJson.decode(response.body());
        } catch (RuntimeException e) {
            return new FetchResult(null, null);
        }
        if (decoded == null) {
            // A non-object body parses to null in the reference and yields
            // no VMs with the status; undecodable JSON yields a null
            // status. The distinction barely matters to callers, which
            // treat both as "no VMs, not a 401".
            return new FetchResult(null, status);
        }
        Map<String, Object> data = WireJson.asMap(decoded);
        if (data == null) {
            // Go's json.Unmarshal into a map rejects non-object bodies.
            return new FetchResult(null, null);
        }
        if (truthy(data.get("error_title")) || truthy(data.get("backend_error_code"))) {
            return new FetchResult(null, status);
        }
        List<Object> vmList = WireJson.asSlice(data.get("vm_list"));
        if (vmList == null) {
            return new FetchResult(null, status);
        }
        List<VM> vms = new ArrayList<>();
        for (Object raw : vmList) {
            Map<String, Object> entry = WireJson.asMap(raw);
            if (entry == null) {
                continue;
            }
            String vmUrl = getString(entry, "vm_ws_url");
            if (vmUrl.isEmpty()) {
                vmUrl = getString(entry, "vm_url");
            }
            String token = getString(entry, "vm_auth_token");
            if (!vmUrl.isEmpty() && !token.isEmpty()) {
                vms.add(new VM(vmUrl, token,
                        getString(entry, "vm_name"),
                        getString(entry, "vm_id"),
                        truthy(entry.get("default"))));
            }
        }
        return new FetchResult(vms, status);
    }

    /**
     * Rotates the device token pair with the refresh token. The returned
     * pairing is null on failure, and the status is the HTTP status that
     * ended the attempt, or null for a transport failure. A 401 means the
     * pairing is gone. The access token is never presented.
     */
    public static RefreshResult refreshDeviceToken(String refreshToken, String deviceID,
            String root, String sdkToken) {
        if (root == null || root.isEmpty()) {
            root = apiRoot("");
        }
        String rawRefresh = refreshToken != null ? refreshToken : "";
        int idx = rawRefresh.lastIndexOf(':');
        if (idx >= 0) {
            rawRefresh = rawRefresh.substring(idx + 1);
        }
        Map<String, Object> tokens;
        try {
            tokens = postRefresh("Bearer hatch_refresh:" + rawRefresh, deviceID, root, sdkToken);
        } catch (HttpStatusError e) {
            return new RefreshResult(null, e.status);
        } catch (TransportError e) {
            return new RefreshResult(null, null);
        }
        return new RefreshResult(tokens, 200);
    }

    /** The HTTP status that ended a refresh attempt (Go's httpStatusError). */
    private static final class HttpStatusError extends Exception {
        final int status;

        HttpStatusError(int status) {
            super("HTTP " + status);
            this.status = status;
        }
    }

    /** A refresh failure with no HTTP status (transport or decode failure). */
    private static final class TransportError extends Exception {
        TransportError(Throwable cause) {
            super(cause);
        }
    }

    private static Map<String, Object> postRefresh(String authHeader, String deviceID,
            String root, String sdkToken) throws HttpStatusError, TransportError {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("device_id", deviceID);
        if (sdkToken != null && !sdkToken.isEmpty()) {
            body.put("sdk_token", sdkToken);
        }
        byte[] encoded = WireJson.marshal(body);
        HttpRequest request;
        try {
            request = HttpRequest.newBuilder(URI.create(root + REFRESH_PATH))
                    .timeout(TIMEOUT)
                    .header("Authorization", authHeader)
                    .header("Content-Type", "application/json")
                    .header("User-Agent", userAgent())
                    .POST(HttpRequest.BodyPublishers.ofByteArray(encoded))
                    .build();
        } catch (RuntimeException e) {
            throw new TransportError(e);
        }
        HttpResponse<byte[]> response;
        try {
            response = httpClient.send(request, HttpResponse.BodyHandlers.ofByteArray());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new TransportError(e);
        } catch (IOException | RuntimeException e) {
            throw new TransportError(e);
        }
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new HttpStatusError(response.statusCode());
        }
        Object decoded;
        try {
            decoded = WireJson.decode(response.body());
        } catch (RuntimeException e) {
            throw new TransportError(e);
        }
        if (decoded == null) {
            return null;
        }
        Map<String, Object> data = WireJson.asMap(decoded);
        if (data == null) {
            throw new TransportError(null);
        }
        Map<String, Object> payload = WireJson.asMap(data.get("payload"));
        if (payload != null) {
            data = payload;
        }
        if (!getString(data, "access_token").isEmpty()
                && !getString(data, "refresh_token").isEmpty()) {
            return data;
        }
        return null;
    }

    private static String getString(Map<String, Object> map, String key) {
        String value = WireJson.asString(map.get(key));
        return value != null ? value : "";
    }

    /** Python/Go-side truthiness as the Go port defines it for API values. */
    private static boolean truthy(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean b) {
            return b;
        }
        if (value instanceof String s) {
            return !s.isEmpty();
        }
        if (value instanceof JNum n) {
            try {
                return n.doubleValue() != 0;
            } catch (RuntimeException e) {
                return false;
            }
        }
        if (value instanceof Number num) {
            return num.doubleValue() != 0;
        }
        return true;
    }
}
