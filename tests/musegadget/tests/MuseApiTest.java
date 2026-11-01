package musegadget.tests;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.Authenticator;
import java.net.CookieHandler;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSession;

import musegadget.museapi.MuseApi;
import musegadget.wirejson.WireJson;

/**
 * Port of the Go museapi tests (museapi_test.go). HTTP is verified through
 * the {@link MuseApi#httpClient} replacement seam with an in-memory stub
 * client (the Go tests' httptest server equivalent; no sockets are used,
 * so the tests also run where direct TCP is unavailable).
 */
public final class MuseApiTest {
    private MuseApiTest() {
    }

    public static void runAll() throws Exception {
        HttpClient original = MuseApi.httpClient;
        try {
            apiRoot();
            userAgentShape();
            fetchVMs();
            fetchVMsErrorShapes();
            refreshDeviceToken();
            refreshUnauthorized();
            transportFailureYieldsNullStatus();
        } finally {
            MuseApi.setHttpClient(original);
        }
    }

    private static void apiRoot() {
        Check.eq("https://api.muse.ai", MuseApi.apiRoot(""), "apiRoot empty");
        Check.eq("https://example.test", MuseApi.apiRoot("https://example.test/"),
                "apiRoot trailing slash");
    }

    private static void userAgentShape() {
        String ua = MuseApi.userAgent();
        Check.isTrue(ua.startsWith("musegadget/0.1.0 (") && ua.contains(") Java/"),
                "userAgent shape: " + ua);
    }

    // ------------------------------------------------------------ stub HTTP

    /** A request captured by the stub client. */
    private record Captured(String method, URI uri, HttpHeaders headers, byte[] body) {
        String header(String name) {
            return headers.firstValue(name).orElse(null);
        }
    }

    /** An HttpResponse with a fixed status and byte body. */
    private record Canned(HttpRequest request, int statusCode, byte[] body)
            implements HttpResponse<byte[]> {
        @Override
        public HttpRequest request() {
            return request;
        }

        @Override
        public Optional<HttpResponse<byte[]>> previousResponse() {
            return Optional.empty();
        }

        @Override
        public HttpHeaders headers() {
            return HttpHeaders.of(Map.of("Content-Type", List.of("application/json")),
                    (name, value) -> true);
        }

        @Override
        public byte[] body() {
            return body;
        }

        @Override
        public Optional<SSLSession> sslSession() {
            return Optional.empty();
        }

        @Override
        public URI uri() {
            return request.uri();
        }

        @Override
        public HttpClient.Version version() {
            return HttpClient.Version.HTTP_1_1;
        }
    }

    @FunctionalInterface
    private interface Responder {
        Canned respond(Captured request);
    }

    /** An HttpClient that answers from memory and records the last request. */
    private static final class StubClient extends HttpClient {
        private final Responder responder;
        volatile Captured lastRequest;

        StubClient(Responder responder) {
            this.responder = responder;
        }

        @Override
        public <T> HttpResponse<T> send(HttpRequest request,
                HttpResponse.BodyHandler<T> handler) throws IOException {
            Captured captured = new Captured(request.method(), request.uri(),
                    request.headers(), captureBody(request));
            lastRequest = captured;
            Canned canned = responder.respond(captured);
            @SuppressWarnings("unchecked")
            HttpResponse<T> response =
                    (HttpResponse<T>) new Canned(request, canned.statusCode(), canned.body());
            return response;
        }

        @Override
        public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request,
                HttpResponse.BodyHandler<T> handler) {
            try {
                return CompletableFuture.completedFuture(send(request, handler));
            } catch (IOException e) {
                return CompletableFuture.failedFuture(e);
            }
        }

        @Override
        public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request,
                HttpResponse.BodyHandler<T> handler,
                HttpResponse.PushPromiseHandler<T> pushPromiseHandler) {
            return sendAsync(request, handler);
        }

        @Override
        public Optional<CookieHandler> cookieHandler() {
            return Optional.empty();
        }

        @Override
        public Optional<Duration> connectTimeout() {
            return Optional.empty();
        }

        @Override
        public Redirect followRedirects() {
            return Redirect.NEVER;
        }

        @Override
        public Optional<ProxySelector> proxy() {
            return Optional.empty();
        }

        @Override
        public SSLContext sslContext() {
            return null;
        }

        @Override
        public SSLParameters sslParameters() {
            return null;
        }

        @Override
        public Optional<Authenticator> authenticator() {
            return Optional.empty();
        }

        @Override
        public Version version() {
            return Version.HTTP_1_1;
        }

        @Override
        public Optional<Executor> executor() {
            return Optional.empty();
        }
    }

    private static byte[] captureBody(HttpRequest request) throws IOException {
        if (request.bodyPublisher().isEmpty()) {
            return new byte[0];
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        CountDownLatch done = new CountDownLatch(1);
        request.bodyPublisher().get().subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(ByteBuffer item) {
                byte[] chunk = new byte[item.remaining()];
                item.get(chunk);
                out.write(chunk, 0, chunk.length);
            }

            @Override
            public void onError(Throwable throwable) {
                done.countDown();
            }

            @Override
            public void onComplete() {
                done.countDown();
            }
        });
        try {
            if (!done.await(5, TimeUnit.SECONDS)) {
                throw new IOException("timed out capturing request body");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        }
        return out.toByteArray();
    }

    private static StubClient stub(int status, String body) {
        return new StubClient(captured -> new Canned(null, status,
                body.getBytes(StandardCharsets.UTF_8)));
    }

    // ------------------------------------------------------------ fetch_vms

    private static void fetchVMs() {
        StubClient client = stub(200, "{\"vm_list\":["
                + "{\"vm_url\":\"wss://a\",\"vm_auth_token\":\"t1\",\"vm_name\":\"A\",\"vm_id\":\"1\"},"
                + "{\"vm_ws_url\":\"wss://b\",\"vm_url\":\"wss://b2\",\"vm_auth_token\":\"t2\","
                + "\"vm_name\":\"B\",\"vm_id\":\"2\",\"default\":true},"
                + "{\"vm_url\":\"wss://c\"},"
                + "{\"vm_auth_token\":\"t4\"},"
                + "\"junk\""
                + "]}");
        MuseApi.setHttpClient(client);
        MuseApi.VMsResult result = MuseApi.fetchVMsWithStatus("tok", "https://api.example.test");
        Check.eq(200, result.status, "fetch status");
        Check.eq("Bearer tok", client.lastRequest.header("Authorization"), "fetch auth header");
        Check.eq("1.0.0", client.lastRequest.header("X-API-Version"), "fetch version header");
        Check.eq("https://api.example.test/fetch_vms", client.lastRequest.uri().toString(),
                "fetch uri");
        Check.eq("GET", client.lastRequest.method(), "fetch method");
        Check.notNull(result.vms, "fetch vms");
        Check.eq(2, result.vms.size(), "fetch vm count");
        Check.eq("wss://a", result.vms.get(0).url, "vm0 url");
        Check.isFalse(result.vms.get(0).isDefault, "vm0 default");
        Check.eq("wss://b", result.vms.get(1).url, "vm1 url prefers ws");
        Check.isTrue(result.vms.get(1).isDefault, "vm1 default");
        Check.eq("2", result.vms.get(1).id, "vm1 id");
    }

    private static void fetchVMsErrorShapes() {
        Object[][] cases = {
                {"unauthorized", 401, "", 401},
                {"error body", 200, "{\"error_title\":\"nope\",\"vm_list\":[]}", 200},
                {"missing vm_list", 200, "{}", 200},
                {"server error", 500, "", 500},
        };
        for (Object[] tc : cases) {
            String name = (String) tc[0];
            int status = (Integer) tc[1];
            String body = (String) tc[2];
            int wantStatus = (Integer) tc[3];
            MuseApi.setHttpClient(stub(status, body));
            MuseApi.VMsResult result =
                    MuseApi.fetchVMsWithStatus("tok", "https://api.example.test");
            Check.isTrue(result.vms == null || result.vms.isEmpty(), name + ": no vms");
            Check.eq(wantStatus, result.status, name + ": status");
        }
        // Undecodable JSON on a 200 yields a null status, as in the reference.
        MuseApi.setHttpClient(stub(200, "not json"));
        MuseApi.VMsResult result = MuseApi.fetchVMsWithStatus("tok", "https://api.example.test");
        Check.isNull(result.status, "bad JSON status is null");
    }

    // ------------------------------------------------------------ refresh

    private static void refreshDeviceToken() {
        StubClient client = stub(200,
                "{\"payload\":{\"access_token\":\"na\",\"refresh_token\":\"nr\",\"extra\":1}}");
        MuseApi.setHttpClient(client);
        String root = "https://api.example.test";
        MuseApi.RefreshResult result = MuseApi.refreshDeviceToken(
                "hatch_refresh:raw123", "homelink-000001", root, "mgst_x");
        Check.eq(200, result.status, "refresh status");
        Check.eq("Bearer hatch_refresh:raw123", client.lastRequest.header("Authorization"),
                "refresh auth (prefix must not double)");
        Check.eq("https://api.example.test/device_token/refresh",
                client.lastRequest.uri().toString(), "refresh uri");
        Check.eq("POST", client.lastRequest.method(), "refresh method");
        Map<String, Object> gotBody = WireJson.decodeMap(client.lastRequest.body());
        Check.eq("homelink-000001", gotBody.get("device_id"), "refresh body device_id");
        Check.eq("mgst_x", gotBody.get("sdk_token"), "refresh body sdk_token");
        Check.notNull(result.pairing, "refresh pairing");
        Check.eq("na", result.pairing.get("access_token"), "refresh access token");
        Check.eq("nr", result.pairing.get("refresh_token"), "refresh token");

        // A bare refresh token gets the prefix.
        MuseApi.refreshDeviceToken("bare", "id", root, "");
        Check.eq("Bearer hatch_refresh:bare", client.lastRequest.header("Authorization"),
                "refresh bare token prefix");
        Map<String, Object> bareBody = WireJson.decodeMap(client.lastRequest.body());
        Check.isFalse(bareBody.containsKey("sdk_token"), "refresh omits empty sdk_token");
    }

    private static void refreshUnauthorized() {
        MuseApi.setHttpClient(stub(401, ""));
        MuseApi.RefreshResult result =
                MuseApi.refreshDeviceToken("x", "id", "https://api.example.test", "");
        Check.isNull(result.pairing, "401 refresh pairing");
        Check.eq(401, result.status, "401 refresh status");
    }

    /** An HttpClient whose sends always fail, for transport-error checks. */
    private static final class FailingClient extends HttpClient {
        @Override
        public Optional<CookieHandler> cookieHandler() {
            return Optional.empty();
        }

        @Override
        public Optional<Duration> connectTimeout() {
            return Optional.empty();
        }

        @Override
        public Redirect followRedirects() {
            return Redirect.NEVER;
        }

        @Override
        public Optional<ProxySelector> proxy() {
            return Optional.empty();
        }

        @Override
        public SSLContext sslContext() {
            return null;
        }

        @Override
        public SSLParameters sslParameters() {
            return null;
        }

        @Override
        public Optional<Authenticator> authenticator() {
            return Optional.empty();
        }

        @Override
        public Version version() {
            return Version.HTTP_1_1;
        }

        @Override
        public Optional<Executor> executor() {
            return Optional.empty();
        }

        @Override
        public <T> HttpResponse<T> send(HttpRequest request,
                HttpResponse.BodyHandler<T> handler) throws IOException {
            throw new IOException("simulated transport failure");
        }

        @Override
        public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request,
                HttpResponse.BodyHandler<T> handler) {
            return CompletableFuture.failedFuture(new IOException("simulated transport failure"));
        }

        @Override
        public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request,
                HttpResponse.BodyHandler<T> handler,
                HttpResponse.PushPromiseHandler<T> pushPromiseHandler) {
            return CompletableFuture.failedFuture(new IOException("simulated transport failure"));
        }
    }

    private static void transportFailureYieldsNullStatus() {
        MuseApi.setHttpClient(new FailingClient());
        MuseApi.VMsResult vms = MuseApi.fetchVMsWithStatus("tok", "http://127.0.0.1:1");
        Check.isNull(vms.status, "fetch transport failure status");
        Check.isNull(vms.vms, "fetch transport failure vms");
        MuseApi.RefreshResult refresh =
                MuseApi.refreshDeviceToken("x", "id", "http://127.0.0.1:1", "");
        Check.isNull(refresh.status, "refresh transport failure status");
        Check.isNull(refresh.pairing, "refresh transport failure pairing");
    }
}
