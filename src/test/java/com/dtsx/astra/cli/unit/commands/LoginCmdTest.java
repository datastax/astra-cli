package com.dtsx.astra.cli.unit.commands;

import com.dtsx.astra.cli.core.models.RefreshToken;
import com.dtsx.astra.cli.core.models.SessionToken;
import com.dtsx.astra.cli.core.config.AstraConfig;
import com.dtsx.astra.cli.core.config.ProfileName;
import com.dtsx.astra.cli.core.exceptions.internal.config.AstraConfigFileException;
import com.dtsx.astra.cli.gateways.weblogin.WebLoginGatewayImpl;
import com.dtsx.astra.cli.operations.LoginOperation;
import com.dtsx.astra.cli.operations.LoginOperation.LoginError;
import com.dtsx.astra.cli.operations.LoginOperation.LoginRequest;
import com.dtsx.astra.cli.operations.LoginOperation.LoginResult;
import com.dtsx.astra.cli.operations.LoginOperation.LoginSuccess;
import com.dtsx.astra.cli.testlib.Fixtures;
import com.dtsx.astra.cli.testlib.extensions.context.TestCliContext;
import com.dtsx.astra.cli.testlib.extensions.context.UseTestCtx;
import com.dtsx.astra.cli.utils.HttpUtils;
import com.dtsx.astra.sdk.utils.AstraEnvironment;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import lombok.SneakyThrows;
import lombok.val;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.*;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Unit tests for the RFC 7636 PKCE login flow in LoginOperation.
 *
 * Each test starts the operation on a background thread, drives the loopback callback itself
 * (simulating what the browser would do after the AS redirects), and asserts the result.
 */
public class LoginCmdTest {

    @UseTestCtx(fs = "jimfs")
    private TestCliContext ctx;

    // -----------------------------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------------------------

    private static final Pattern PORT_RE = Pattern.compile("127\\.0\\.0\\.1:(\\d+)/callback");

    private static final String AUTHORIZE_PATH = "/v2/oauth/authorize";

    /** The issuer of the mock authorization server of the latest login (its base URL); simulated callbacks echo it as {@code iss} (RFC 9207). */
    private String mockIssuer;

    /**
     * Starts a {@link LoginOperation} on a background thread and returns its Future.
     * The test drives the callback and mock token endpoint itself.
     */
    private Future<LoginResult> startOperation(LoginRequest request) {
        val exec = Executors.newSingleThreadExecutor();
        return exec.submit(() -> new LoginOperation(ctx.get(), new WebLoginGatewayImpl(ctx.get()), request, url -> { /* a test must not open a real browser */ }).execute());
    }

    /**
     * Polls stdout until the printed authorize URL appears, then returns that line
     * (URL-decoded so encoded redirect_uri params are readable).
     */
    private String waitForAuthorizeUrl() {
        return waitForAuthorizeUrl(0);
    }

    /** Like {@link #waitForAuthorizeUrl()}, for a later login in the same test: skips the URLs printed by the first {@code alreadyPrinted} logins. */
    @SneakyThrows
    private String waitForAuthorizeUrl(int alreadyPrinted) {
        for (int i = 0; i < 200; i++) {
            Thread.sleep(30);
            val lines = ctx.rawOutput().stream()
                .map(TestCliContext.OutputLine::unwrap)
                .map(s -> URLDecoder.decode(s, StandardCharsets.UTF_8))
                .filter(s -> s.contains("127.0.0.1:"))
                .toList();
            if (lines.size() > alreadyPrinted) {
                val line = lines.get(alreadyPrinted);
                mockIssuer = line.substring(line.indexOf("http://"), line.indexOf(AUTHORIZE_PATH));
                return line;
            }
        }
        return null;
    }

    /** Parse {@code 127.0.0.1:PORT/callback} from the printed authorize URL line. */
    private static int portFrom(String authorizeUrl) {
        val m = PORT_RE.matcher(authorizeUrl);
        assertThat(m.find()).as("port must be present in authorize URL").isTrue();
        return Integer.parseInt(m.group(1));
    }

    /**
     * Extract the value of a query parameter from the printed authorize URL.
     * The URL is already URL-decoded by {@link #waitForAuthorizeUrl()}, so we match literally.
     */
    private static String queryParam(String url, String name) {
        val pattern = Pattern.compile("[?&]" + Pattern.quote(name) + "=([^&]+)");
        val m = pattern.matcher(url);
        assertThat(m.find()).as("'" + name + "' must be present in authorize URL").isTrue();
        return m.group(1);
    }

    /** Send a GET to the loopback callback simulating a browser redirect from the AS, with the given {@code iss} (omitted when null). */
    @SneakyThrows
    private static int sendCallback(int port, String code, String state, String iss) {
        val raw = "http://127.0.0.1:" + port + "/callback"
            + "?code=" + URLEncoder.encode(code, StandardCharsets.UTF_8)
            + "&state=" + URLEncoder.encode(state, StandardCharsets.UTF_8)
            + (iss == null ? "" : "&iss=" + URLEncoder.encode(iss, StandardCharsets.UTF_8));
        return get(raw);
    }

    private int sendCallback(int port, String code, String state) {
        return sendCallback(port, code, state, mockIssuer);
    }

    /** Send an error callback (AS rejected the request), carrying the mock issuer as {@code iss}. */
    @SneakyThrows
    private int sendErrorCallback(int port, String error, String description) {
        val raw = "http://127.0.0.1:" + port + "/callback"
            + "?error=" + URLEncoder.encode(error, StandardCharsets.UTF_8)
            + "&error_description=" + URLEncoder.encode(description, StandardCharsets.UTF_8)
            + "&iss=" + URLEncoder.encode(mockIssuer, StandardCharsets.UTF_8);
        return get(raw);
    }

    @SneakyThrows
    private static int get(String raw) {
        val conn = (HttpURLConnection) new URL(raw).openConnection();
        conn.setRequestMethod("GET");
        conn.setConnectTimeout(5_000);
        conn.setReadTimeout(5_000);
        int rc = conn.getResponseCode();
        conn.disconnect();
        return rc;
    }

    /**
     * Mock session service serving the discovery document and the authorize endpoint. Its
     * discovery document points the flow at this same server.
     */
    private static HttpServer newMockAuthServer() {
        return newMockAuthServer(null, "[\"S256\"]", 302);
    }

    /** {@code issuer} null means the server's own base URL, which is what the login URL points at. */
    @SneakyThrows
    private static HttpServer newMockAuthServer(String issuer, String challengeMethodsJson, int authorizeStatus) {
        val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        val base = "http://127.0.0.1:" + server.getAddress().getPort();

        server.createContext("/.well-known/oauth-authorization-server", exchange -> respond(exchange, 200, "application/json",
            "{\"issuer\":\"" + (issuer != null ? issuer : base) + "\","
                + "\"authorization_endpoint\":\"" + base + AUTHORIZE_PATH + "\","
                + "\"token_endpoint\":\"" + base + "/v2/oauth/token\","
                + "\"revocation_endpoint\":\"" + base + "/v2/oauth/revoke\","
                + "\"code_challenge_methods_supported\":" + challengeMethodsJson + "}"));

        server.createContext(AUTHORIZE_PATH, exchange -> {
            if (authorizeStatus == 302) {
                exchange.getResponseHeaders().set("Location", "https://portal.test.example/consent");
                respond(exchange, 302, "text/plain", "");
            } else {
                respond(exchange, authorizeStatus, "text/plain", "invalid redirect_uri");
            }
        });

        return server;
    }

    @SneakyThrows
    private static void respond(HttpExchange exchange, int status, String contentType, String body) {
        val bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.sendResponseHeaders(status, bytes.length);
        try (val os = exchange.getResponseBody()) { os.write(bytes); }
    }

    /**
     * Verify the PKCE S256 contract: SHA-256 of the verifier must equal the challenge.
     * Both verifier and challenge come from the *printed* authorize URL so the test
     * confirms the operation advertised the right values.
     */
    private static void assertChallengeMathChecksOut(String codeVerifier, String codeChallenge) throws Exception {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(codeVerifier.getBytes(StandardCharsets.US_ASCII));
        val expected = Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        assertThat(codeChallenge).as("code_challenge must equal BASE64URL(SHA256(code_verifier))")
            .isEqualTo(expected);
    }

    // -----------------------------------------------------------------------------------------
    // Test – loopback server and happy path
    // -----------------------------------------------------------------------------------------

    @Nested
    class loopback_server {

        @Test
        @SneakyThrows
        void receives_code_exchanges_for_token_and_writes_profile() {
            val fakeJwt = "eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJ1c2VyMSJ9.sig";
            val fakeCode = "auth-code-abc123";
            val dbEndpoint = "https://1e609420-3120-499d-bc90-60af90190ef5-us-east-2.apps.astra-dev.datastax.com";
            val expectedResource = dbEndpoint;

            // Spin up a mock POST /v2/oauth/token endpoint
            val mockTokenServer = newMockAuthServer();
            val tokenEndpointCalled = new CountDownLatch(1);
            val receivedVerifier = new java.util.concurrent.atomic.AtomicReference<String>();

            mockTokenServer.createContext("/v2/oauth/token", exchange -> {
                val bodyBytes = exchange.getRequestBody().readAllBytes();
                val body = new String(bodyBytes, StandardCharsets.UTF_8);
                val params = HttpUtils.formDecode(body);

                assertThat(params).containsEntry("grant_type", "authorization_code");
                assertThat(params).containsEntry("code", fakeCode);
                assertThat(params).containsEntry("client_id", "astra-cli");
                assertThat(params).containsKey("code_verifier");
                assertThat(params.get("redirect_uri")).startsWith("http://127.0.0.1:");

                assertThat(params).containsEntry("resource", expectedResource);

                receivedVerifier.set(params.get("code_verifier"));

                val resp = ("{\"access_token\":\"" + fakeJwt + "\",\"token_type\":\"Bearer\",\"expires_in\":3600,\"refresh_token\":\"refresh-token\"}").getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, resp.length);
                try (val os = exchange.getResponseBody()) { os.write(resp); }
                tokenEndpointCalled.countDown();
            });
            mockTokenServer.start();
            int mockPort = mockTokenServer.getAddress().getPort();

            try {
                // Use http://127.0.0.1:<mockPort>/v1/login so sessionBase = http://127.0.0.1:<mockPort>
                val loginBaseUrl = "http://127.0.0.1:" + mockPort + "/v1/login";
                val request = new LoginRequest(
                    Optional.of(loginBaseUrl),
                    Optional.of(ProfileName.mkUnsafe("pkce-profile")),
                    true,
                    Optional.empty(),
                    List.of(dbEndpoint), Optional.empty(), Optional.empty()
                );
                val future = startOperation(request);

                val authorizeUrl = waitForAuthorizeUrl();
                assertThat(authorizeUrl).as("authorize URL must be printed").isNotNull();

                // The authorize request goes to the endpoint from the discovery document
                assertThat(authorizeUrl).contains("/v2/oauth/authorize?");

                // Verify PKCE params are present
                assertThat(queryParam(authorizeUrl, "response_type")).isEqualTo("code");
                assertThat(queryParam(authorizeUrl, "client_id")).isEqualTo("astra-cli");
                assertThat(queryParam(authorizeUrl, "code_challenge_method")).isEqualTo("S256");
                assertThat(queryParam(authorizeUrl, "resource")).isEqualTo(expectedResource);
                assertThat(queryParam(authorizeUrl, "redirect_uri")).startsWith("http://127.0.0.1:");

                val printedChallenge = queryParam(authorizeUrl, "code_challenge");
                val state = queryParam(authorizeUrl, "state");
                val callbackPort = portFrom(authorizeUrl);

                // Send the browser callback with code + matching state + issuer
                val httpStatus = sendCallback(callbackPort, fakeCode, state);
                assertThat(httpStatus).isEqualTo(200);

                val result = future.get(10, TimeUnit.SECONDS);
                assertThat(result).isInstanceOf(LoginSuccess.class);

                // Verify the verifier/challenge math
                assertThat(tokenEndpointCalled.await(3, TimeUnit.SECONDS)).isTrue();
                assertChallengeMathChecksOut(receivedVerifier.get(), printedChallenge);

                // Profile must be persisted
                val config = AstraConfig.readAstraConfigFile(ctx.get(), null, false);
                val saved = config.lookupProfile(ProfileName.mkUnsafe("pkce-profile"));
                assertThat(saved).isPresent();
                assertThat(saved.get().token().unsafeUnwrap()).isEqualTo(fakeJwt);
            } finally {
                mockTokenServer.stop(0);
            }
        }
    }

    // -----------------------------------------------------------------------------------------
    // Test – authorization server metadata (RFC 8414) and pre-flight
    // -----------------------------------------------------------------------------------------

    @Nested
    class authorization_server_metadata {

        @Test
        @SneakyThrows
        void trailing_slash_in_the_login_url_is_ignored() {
            val mockServer = newMockAuthServer();
            mockServer.createContext("/v2/oauth/token", exchange -> respond(exchange, 200, "application/json",
                "{\"access_token\":\"eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJ1c2VyNiJ9.sig\",\"token_type\":\"Bearer\",\"expires_in\":3600,\"refresh_token\":\"refresh-token\"}"));
            mockServer.start();

            try {
                val future = startOperation(new LoginRequest(
                    Optional.of("http://127.0.0.1:" + mockServer.getAddress().getPort() + "/"),
                    Optional.of(ProfileName.mkUnsafe("slash-profile")),
                    false, Optional.empty(), List.of(), Optional.empty(), Optional.empty()
                ));

                val authorizeUrl = waitForAuthorizeUrl();
                assertThat(authorizeUrl).isNotNull();
                sendCallback(portFrom(authorizeUrl), "fake-code", queryParam(authorizeUrl, "state"));

                assertThat(future.get(10, TimeUnit.SECONDS)).isInstanceOf(LoginSuccess.class);
            } finally {
                mockServer.stop(0);
            }
        }

        @Test
        @SneakyThrows
        void preserves_existing_query_in_authorization_endpoint() {
            val mockServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            val base = "http://127.0.0.1:" + mockServer.getAddress().getPort();

            mockServer.createContext("/.well-known/oauth-authorization-server", exchange -> respond(exchange, 200, "application/json",
                "{\"issuer\":\"" + base + "\","
                    + "\"authorization_endpoint\":\"" + base + AUTHORIZE_PATH + "?tenant=astra\","
                    + "\"token_endpoint\":\"" + base + "/v2/oauth/token\","
                    + "\"revocation_endpoint\":\"" + base + "/v2/oauth/revoke\","
                    + "\"code_challenge_methods_supported\":[\"S256\"]}"));

            mockServer.createContext(AUTHORIZE_PATH, exchange -> {
                exchange.getResponseHeaders().set("Location", "https://portal.test.example/consent");
                respond(exchange, 302, "text/plain", "");
            });

            mockServer.createContext("/v2/oauth/token", exchange -> respond(exchange, 200, "application/json",
                "{\"access_token\":\"eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJ1c2VyNiJ9.sig\",\"token_type\":\"Bearer\",\"expires_in\":3600,\"refresh_token\":\"refresh-token\"}"));
            mockServer.start();

            try {
                val future = startOperation(new LoginRequest(
                    Optional.of(base),
                    Optional.of(ProfileName.mkUnsafe("query-profile")),
                    false, Optional.empty(), List.of(), Optional.empty(), Optional.empty()
                ));

                val authorizeUrl = waitForAuthorizeUrl();
                assertThat(authorizeUrl).isNotNull();
                assertThat(authorizeUrl).contains("?tenant=astra&response_type=code");
                sendCallback(portFrom(authorizeUrl), "fake-code", queryParam(authorizeUrl, "state"));

                assertThat(future.get(10, TimeUnit.SECONDS)).isInstanceOf(LoginSuccess.class);
            } finally {
                mockServer.stop(0);
            }
        }

        @Test
        @SneakyThrows
        void refuses_to_start_when_the_server_does_not_advertise_s256() {
            val mockServer = newMockAuthServer(null, "[\"plain\"]", 302);
            mockServer.start();

            try {
                val result = startOperation(new LoginRequest(
                    Optional.of("http://127.0.0.1:" + mockServer.getAddress().getPort() + "/v1/login"),
                    Optional.of(ProfileName.mkUnsafe("nos256-profile")),
                    false, Optional.empty(), List.of(), Optional.empty(), Optional.empty()
                )).get(10, TimeUnit.SECONDS);

                assertThat(result)
                    .asInstanceOf(InstanceOfAssertFactories.type(LoginError.class))
                    .satisfies(e -> assertThat(e.message()).contains("S256"));
                assertThat(ctx.rawOutput().stream().map(TestCliContext.OutputLine::unwrap)).noneMatch(l -> l.contains("127.0.0.1:"));
            } finally {
                mockServer.stop(0);
            }
        }

        @Test
        @SneakyThrows
        void environment_is_taken_from_the_database_endpoint() {
            val mockServer = newMockAuthServer();
            mockServer.createContext("/v2/oauth/token", exchange -> respond(exchange, 200, "application/json",
                "{\"access_token\":\"eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJ1c2VyNyJ9.sig\",\"token_type\":\"Bearer\",\"expires_in\":3600,\"refresh_token\":\"refresh-token\"}"));
            mockServer.start();
            val devDb = "https://1e609420-3120-499d-bc90-60af90190ef5-us-east-2.apps.astra-dev.datastax.com";

            try {
                val future = startOperation(new LoginRequest(
                    Optional.of("http://127.0.0.1:" + mockServer.getAddress().getPort() + "/v1/login"),
                    Optional.of(ProfileName.mkUnsafe("dev-profile")),
                    false,
                    Optional.empty(),
                    List.of(devDb), Optional.empty(), Optional.empty()
                ));

                val authorizeUrl = waitForAuthorizeUrl();
                assertThat(authorizeUrl).isNotNull();
                sendCallback(portFrom(authorizeUrl), "fake-code", queryParam(authorizeUrl, "state"));
                assertThat(future.get(10, TimeUnit.SECONDS)).isInstanceOf(LoginSuccess.class);

                val section = AstraConfig.readAstraConfigFile(ctx.get(), null, false).lookupSection("dev-profile").orElseThrow();
                assertThat(section.lookupKey(AstraConfig.ENV_KEY)).hasValue("DEV");
            } finally {
                mockServer.stop(0);
            }
        }

        @Test
        @SneakyThrows
        void notes_that_no_database_is_requested_when_none_is_given() {
            val mockServer = newMockAuthServer();
            mockServer.start();

            try {
                val future = startOperation(new LoginRequest(
                    Optional.of("http://127.0.0.1:" + mockServer.getAddress().getPort() + "/v1/login"),
                    Optional.of(ProfileName.mkUnsafe("warn-profile")),
                    false, Optional.empty(), List.of(), Optional.empty(), Optional.empty()
                ));

                val authorizeUrl = waitForAuthorizeUrl();
                assertThat(authorizeUrl).isNotNull();
                val output = ctx.rawOutput().stream().map(TestCliContext.OutputLine::unwrap).toList();
                assertThat(output).anyMatch(l -> l.contains("no --db-endpoint was given") && l.contains("you can choose in the browser"));
                assertThat(output).noneMatch(l -> l.contains("not bound"));
                sendCallback(portFrom(authorizeUrl), "fake-code", queryParam(authorizeUrl, "state"));
                future.get(10, TimeUnit.SECONDS);
            } finally {
                mockServer.stop(0);
            }
        }
    }

    // -----------------------------------------------------------------------------------------
    // Test – RFC 8707 resource indicator
    // -----------------------------------------------------------------------------------------

    @Nested
    class resource_indicator {

        private static final String FAKE_JWT = "eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJ1c2VyMSJ9.sig";

        /** Runs a full login against a mock token endpoint; returns the token request's form params. */
        @SneakyThrows
        private Map<String, String> loginAndCaptureTokenRequest(LoginRequestFactory requestFactory, java.util.function.Consumer<String> authorizeUrlCheck) {
            val tokenParams = new java.util.concurrent.atomic.AtomicReference<Map<String, String>>();
            val mockServer = newMockAuthServer();
            mockServer.createContext("/v2/oauth/token", exchange -> {
                tokenParams.set(HttpUtils.formDecode(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
                val resp = ("{\"access_token\":\"" + FAKE_JWT + "\",\"token_type\":\"Bearer\",\"expires_in\":3600,\"refresh_token\":\"refresh-token\"}").getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, resp.length);
                try (val os = exchange.getResponseBody()) { os.write(resp); }
            });
            mockServer.start();

            try {
                val future = startOperation(requestFactory.make("http://127.0.0.1:" + mockServer.getAddress().getPort() + "/v1/login"));
                val authorizeUrl = waitForAuthorizeUrl();
                assertThat(authorizeUrl).isNotNull();
                authorizeUrlCheck.accept(authorizeUrl);

                sendCallback(portFrom(authorizeUrl), "fake-code", queryParam(authorizeUrl, "state"));
                assertThat(future.get(10, TimeUnit.SECONDS)).isInstanceOf(LoginSuccess.class);
            } finally {
                mockServer.stop(0);
            }
            return tokenParams.get();
        }

        private interface LoginRequestFactory {
            LoginRequest make(String loginUrl);
        }

        @Test
        void no_scope_is_sent_unless_the_flag_is_given() {
            loginAndCaptureTokenRequest(
                url -> new LoginRequest(
                    Optional.of(url), Optional.of(ProfileName.mkUnsafe("scope-none")), false,
                    Optional.empty(),
                    List.of("https://1e609420-3120-499d-bc90-60af90190ef5-us-east-2.apps.astra.datastax.com"), Optional.empty(), Optional.empty()
                ),
                authorizeUrl -> assertThat(authorizeUrl).doesNotContain("scope=")
            );
        }

        @Test
        void blank_scope_is_not_sent() {
            loginAndCaptureTokenRequest(
                url -> new LoginRequest(
                    Optional.of(url), Optional.of(ProfileName.mkUnsafe("scope-blank")), false,
                    Optional.empty(), List.of(), Optional.of("   "), Optional.empty()
                ),
                authorizeUrl -> assertThat(authorizeUrl).doesNotContain("scope=")
            );
        }

        @Test
        void explicit_scope_is_sent_normalized() {
            loginAndCaptureTokenRequest(
                url -> new LoginRequest(
                    Optional.of(url), Optional.of(ProfileName.mkUnsafe("scope-explicit")), false,
                    Optional.empty(), List.of(),
                    Optional.of("  astra:devops:db:read   astra:db:read "), Optional.empty()
                ),
                authorizeUrl -> assertThat(queryParam(authorizeUrl, "scope")).isEqualTo("astra:devops:db:read astra:db:read")
            );
        }

        @Test
        void no_resource_is_sent_without_a_target_database() {
            val params = loginAndCaptureTokenRequest(
                url -> new LoginRequest(Optional.of(url), Optional.of(ProfileName.mkUnsafe("nores-profile")), false, Optional.empty(), List.of(), Optional.empty(), Optional.empty()),
                authorizeUrl -> assertThat(authorizeUrl).doesNotContain("resource=")
            );

            assertThat(params).doesNotContainKey("resource");
        }

        @Test
        void explicit_resource_wins_over_database() {
            val params = loginAndCaptureTokenRequest(
                url -> new LoginRequest(
                    Optional.of(url), Optional.of(ProfileName.mkUnsafe("explicit-profile")), false,
                    Optional.of("https://explicit.example/v1/resource"),
                    List.of("https://1e609420-3120-499d-bc90-60af90190ef5-us-east-2.apps.astra.datastax.com"), Optional.empty(), Optional.empty()
                ),
                authorizeUrl -> assertThat(queryParam(authorizeUrl, "resource")).isEqualTo("https://explicit.example/v1/resource")
            );

            assertThat(params).containsEntry("resource", "https://explicit.example/v1/resource");
        }

        @Test
        void database_url_is_the_resource_for_a_database_login() {
            val params = loginAndCaptureTokenRequest(
                url -> new LoginRequest(
                    Optional.of(url), Optional.of(ProfileName.mkUnsafe("db-profile")), false,
                    Optional.empty(),
                    List.of(" https://1E609420-3120-499D-BC90-60AF90190EF5-us-east-2.apps.astra.datastax.com/api/json/v1/ks "), Optional.empty(), Optional.empty()
                ),
                authorizeUrl -> assertThat(queryParam(authorizeUrl, "resource"))
                    .isEqualTo("https://1e609420-3120-499d-bc90-60af90190ef5-us-east-2.apps.astra.datastax.com")
            );

            assertThat(params).containsEntry("resource", "https://1e609420-3120-499d-bc90-60af90190ef5-us-east-2.apps.astra.datastax.com");
        }

        @Test
        void no_role_is_ever_sent_on_the_authorize_request() {
            loginAndCaptureTokenRequest(
                url -> new LoginRequest(Optional.of(url), Optional.of(ProfileName.mkUnsafe("norole-profile")), false, Optional.empty(), List.of(), Optional.empty(), Optional.empty()),
                authorizeUrl -> assertThat(authorizeUrl).doesNotContain("role=")
            );
        }

        @Test
        @SneakyThrows
        void invalid_database_endpoint_fails_before_opening_the_browser() {
            val db = "1e609420-3120-499d-bc90-60af90190ef5-us-east-2";

            for (val endpoint : new String[] {
                "https://example.com",
                "http://" + db + ".apps.astra.datastax.com",
                db + ".apps.astra.datastax.com",
                "https://" + db + ".apps.astra.datastax.com.example.com",
                "https://" + db + ".example.com/.apps.astra.datastax.com",
                "https://evil@" + db + ".apps.astra.datastax.com",
                "https://" + db + ".apps.astra.datastax.com:8443",
                "https://my-db.apps.astra.datastax.com",
                "https://1e609420-3120-499d-bc90-60af90190ef5.apps.astra.datastax.com",
            }) {
                val future = startOperation(new LoginRequest(
                    Optional.of("http://127.0.0.1:1/v1/login"), Optional.of(ProfileName.mkUnsafe("baddb-profile")), false,
                    Optional.empty(),
                    List.of(endpoint), Optional.empty(), Optional.empty()
                ));

                assertThat(future.get(10, TimeUnit.SECONDS))
                    .as(endpoint)
                    .asInstanceOf(InstanceOfAssertFactories.type(LoginError.class))
                    .satisfies(e -> assertThat(e.message()).contains("Not a valid Astra database endpoint"));
            }
            assertThat(ctx.rawOutput().stream().map(TestCliContext.OutputLine::unwrap)).noneMatch(l -> l.contains("authorize"));
        }

        @Test
        void each_database_endpoint_is_sent_as_its_own_resource() {
            val db1 = "https://1e609420-3120-499d-bc90-60af90190ef5-us-east-2.apps.astra.datastax.com";
            val db2 = "https://2e609420-3120-499d-bc90-60af90190ef5-eu-west-1.apps.astra.datastax.com";

            val params = loginAndCaptureTokenRequest(
                url -> new LoginRequest(
                    Optional.of(url), Optional.of(ProfileName.mkUnsafe("multi-db-profile")), false,
                    Optional.empty(), List.of(db1 + "/api/json/v1/ks", db2, db1), Optional.empty(), Optional.empty()
                ),
                authorizeUrl -> {
                    val resources = Pattern.compile("[?&]resource=([^&]+)").matcher(authorizeUrl).results().map(r -> r.group(1)).toList();
                    assertThat(resources).containsExactly(db1, db2);
                }
            );

            assertThat(params).containsEntry("resource", db1);
        }

        @Test
        @SneakyThrows
        void database_endpoints_from_different_environments_fail_before_opening_the_browser() {
            val future = startOperation(new LoginRequest(
                Optional.of("http://127.0.0.1:1/v1/login"), Optional.of(ProfileName.mkUnsafe("mixed-env-profile")), false,
                Optional.empty(),
                List.of(
                    "https://1e609420-3120-499d-bc90-60af90190ef5-us-east-2.apps.astra.datastax.com",
                    "https://2e609420-3120-499d-bc90-60af90190ef5-us-east-2.apps.astra-dev.datastax.com"
                ),
                Optional.empty(), Optional.empty()
            ));

            assertThat(future.get(10, TimeUnit.SECONDS))
                .asInstanceOf(InstanceOfAssertFactories.type(LoginError.class))
                .satisfies(e -> assertThat(e.message()).contains("different Astra environments"));
            assertThat(ctx.rawOutput().stream().map(TestCliContext.OutputLine::unwrap)).noneMatch(l -> l.contains("authorize"));
        }

        @Test
        @SneakyThrows
        void the_local_environment_has_no_login_server_and_needs_a_login_url() {
            val future = startOperation(new LoginRequest(
                Optional.empty(), Optional.of(ProfileName.mkUnsafe("nologinurl-profile")), false,
                Optional.empty(), List.of(), Optional.empty(), Optional.of(AstraEnvironment.local("http://127.0.0.1:1"))
            ));

            assertThat(future.get(10, TimeUnit.SECONDS))
                .asInstanceOf(InstanceOfAssertFactories.type(LoginError.class))
                .satisfies(e -> assertThat(e.message()).contains("LOCAL").contains("--login-url"));
            assertThat(ctx.rawOutput().stream().map(TestCliContext.OutputLine::unwrap)).noneMatch(l -> l.contains("authorize"));
        }

        @Test
        @SneakyThrows
        void environment_flag_must_match_the_database_endpoints() {
            val future = startOperation(new LoginRequest(
                Optional.of("http://127.0.0.1:1/v1/login"), Optional.of(ProfileName.mkUnsafe("mismatch-profile")), false,
                Optional.empty(), List.of("https://1e609420-3120-499d-bc90-60af90190ef5-us-east-2.apps.astra-dev.datastax.com"), Optional.empty(), Optional.of(AstraEnvironment.PROD)
            ));

            assertThat(future.get(10, TimeUnit.SECONDS))
                .asInstanceOf(InstanceOfAssertFactories.type(LoginError.class))
                .satisfies(e -> assertThat(e.message()).contains("DEV").contains("PROD").contains("--env"));
        }

        @Test
        @SneakyThrows
        void environment_flag_is_stored_on_the_profile() {
            val mockServer = newMockAuthServer();
            mockServer.createContext("/v2/oauth/token", exchange -> respond(exchange, 200, "application/json",
                "{\"access_token\":\"eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJ1c2VyNyJ9.sig\",\"token_type\":\"Bearer\",\"expires_in\":3600,\"refresh_token\":\"refresh-token\"}"));
            mockServer.start();

            try {
                val future = startOperation(new LoginRequest(
                    Optional.of("http://127.0.0.1:" + mockServer.getAddress().getPort() + "/v1/login"),
                    Optional.of(ProfileName.mkUnsafe("test-env-profile")), false,
                    Optional.empty(), List.of(), Optional.empty(), Optional.of(AstraEnvironment.TEST)
                ));

                val authorizeUrl = waitForAuthorizeUrl();
                assertThat(authorizeUrl).isNotNull();
                sendCallback(portFrom(authorizeUrl), "fake-code", queryParam(authorizeUrl, "state"));
                assertThat(future.get(10, TimeUnit.SECONDS)).isInstanceOf(LoginSuccess.class);

                val section = AstraConfig.readAstraConfigFile(ctx.get(), null, false).lookupSection("test-env-profile").orElseThrow();
                assertThat(section.lookupKey(AstraConfig.ENV_KEY)).hasValue("TEST");
            } finally {
                mockServer.stop(0);
            }
        }
    }

    // -----------------------------------------------------------------------------------------
    // Test – state mismatch
    // -----------------------------------------------------------------------------------------

    @Nested
    class state_validation {

        @Test
        @SneakyThrows
        void rejects_callback_with_wrong_state() {
            val mockTokenServer = newMockAuthServer();
            mockTokenServer.createContext("/v2/oauth/token", exchange -> {
                // should never be reached
                exchange.sendResponseHeaders(500, 0);
                exchange.getResponseBody().close();
            });
            mockTokenServer.start();
            int mockPort = mockTokenServer.getAddress().getPort();

            try {
                val loginBaseUrl = "http://127.0.0.1:" + mockPort + "/v1/login";
                val future = startOperation(new LoginRequest(
                    Optional.of(loginBaseUrl),
                    Optional.of(ProfileName.mkUnsafe("state-profile")),
                    false, Optional.empty(), List.of(), Optional.empty(), Optional.empty()
                ));

                val authorizeUrl = waitForAuthorizeUrl();
                assertThat(authorizeUrl).isNotNull();
                val callbackPort = portFrom(authorizeUrl);

                // Send a callback with a different state value
                sendCallback(callbackPort, "somecode", "WRONG-STATE-VALUE");

                val result = future.get(10, TimeUnit.SECONDS);
                assertThat(result)
                    .asInstanceOf(InstanceOfAssertFactories.type(LoginError.class))
                    .satisfies(e -> assertThat(e.message()).containsIgnoringCase("state"));
            } finally {
                mockTokenServer.stop(0);
            }
        }
    }

    // -----------------------------------------------------------------------------------------
    // Test – issuer (RFC 9207) on the callback
    // -----------------------------------------------------------------------------------------

    @Nested
    class issuer_validation {

        @Test
        @SneakyThrows
        void rejects_callback_from_a_different_issuer_without_exchanging_the_code() {
            val mockTokenServer = newMockAuthServer();
            val tokenCalled = new CountDownLatch(1);
            mockTokenServer.createContext("/v2/oauth/token", exchange -> {
                tokenCalled.countDown();
                exchange.sendResponseHeaders(500, 0);
                exchange.getResponseBody().close();
            });
            mockTokenServer.start();

            try {
                val future = startOperation(new LoginRequest(
                    Optional.of("http://127.0.0.1:" + mockTokenServer.getAddress().getPort() + "/v1/login"),
                    Optional.of(ProfileName.mkUnsafe("iss-profile")),
                    false, Optional.empty(), List.of(), Optional.empty(), Optional.empty()
                ));

                val authorizeUrl = waitForAuthorizeUrl();
                assertThat(authorizeUrl).isNotNull();
                val state = queryParam(authorizeUrl, "state");
                sendCallback(portFrom(authorizeUrl), "fake-code", state, "https://evil.example");

                assertThat(future.get(10, TimeUnit.SECONDS))
                    .asInstanceOf(InstanceOfAssertFactories.type(LoginError.class))
                    .satisfies(e -> assertThat(e.message()).contains("issuer"));
                assertThat(tokenCalled.await(1, TimeUnit.SECONDS)).isFalse();
            } finally {
                mockTokenServer.stop(0);
            }
        }

        @Test
        @SneakyThrows
        void rejects_callback_without_an_issuer() {
            val mockServer = newMockAuthServer();
            mockServer.start();

            try {
                val future = startOperation(new LoginRequest(
                    Optional.of("http://127.0.0.1:" + mockServer.getAddress().getPort() + "/v1/login"),
                    Optional.of(ProfileName.mkUnsafe("noiss-profile")),
                    false, Optional.empty(), List.of(), Optional.empty(), Optional.empty()
                ));

                val authorizeUrl = waitForAuthorizeUrl();
                assertThat(authorizeUrl).isNotNull();
                val state = queryParam(authorizeUrl, "state");
                sendCallback(portFrom(authorizeUrl), "fake-code", state, null);

                assertThat(future.get(10, TimeUnit.SECONDS))
                    .asInstanceOf(InstanceOfAssertFactories.type(LoginError.class))
                    .satisfies(e -> assertThat(e.message()).contains("issuer"));
            } finally {
                mockServer.stop(0);
            }
        }
    }

    // -----------------------------------------------------------------------------------------
    // Test – error callback from AS
    // -----------------------------------------------------------------------------------------

    @Nested
    class error_callback {

        @Test
        @SneakyThrows
        void returns_login_error_when_as_sends_error_response() {
            val mockTokenServer = newMockAuthServer();
            mockTokenServer.createContext("/v2/oauth/token", exchange -> {
                exchange.sendResponseHeaders(500, 0);
                exchange.getResponseBody().close();
            });
            mockTokenServer.start();
            int mockPort = mockTokenServer.getAddress().getPort();

            try {
                val loginBaseUrl = "http://127.0.0.1:" + mockPort + "/v1/login";
                val future = startOperation(new LoginRequest(
                    Optional.of(loginBaseUrl),
                    Optional.of(ProfileName.mkUnsafe("err-profile")),
                    false, Optional.empty(), List.of(), Optional.empty(), Optional.empty()
                ));

                val authorizeUrl = waitForAuthorizeUrl();
                assertThat(authorizeUrl).isNotNull();
                val callbackPort = portFrom(authorizeUrl);

                sendErrorCallback(callbackPort, "access_denied", "The user denied the request.");

                val result = future.get(10, TimeUnit.SECONDS);
                assertThat(result)
                    .asInstanceOf(InstanceOfAssertFactories.type(LoginError.class))
                    .satisfies(e -> {
                        assertThat(e.message()).containsIgnoringCase("access_denied");
                        assertThat(e.message()).contains("user denied");
                        assertThat(e.message()).contains("No profile was saved");
                    });
            } finally {
                mockTokenServer.stop(0);
            }
        }
    }

    // -----------------------------------------------------------------------------------------
    // Test – the browser is answered right away, with a neutral page
    // -----------------------------------------------------------------------------------------

    @Nested
    class browser_page {

        @SneakyThrows
        private String getBody(String raw) {
            val conn = (HttpURLConnection) new URL(raw).openConnection();
            conn.setConnectTimeout(5_000);
            conn.setReadTimeout(5_000);
            try (val in = conn.getInputStream()) {
                return new String(in.readAllBytes(), StandardCharsets.UTF_8);
            } finally {
                conn.disconnect();
            }
        }

        private String callbackUrl(String authorizeUrl, String query) {
            return "http://127.0.0.1:" + portFrom(authorizeUrl) + "/callback?" + query;
        }

        private String validCallbackUrl(String authorizeUrl) {
            return callbackUrl(authorizeUrl, "code=fake-code&state=" + URLEncoder.encode(queryParam(authorizeUrl, "state"), StandardCharsets.UTF_8)
                + "&iss=" + URLEncoder.encode(mockIssuer, StandardCharsets.UTF_8));
        }

        private Future<LoginResult> startLogin(HttpServer mockServer, String profile) {
            return startOperation(new LoginRequest(
                Optional.of("http://127.0.0.1:" + mockServer.getAddress().getPort() + "/v1/login"),
                Optional.of(ProfileName.mkUnsafe(profile)),
                false, Optional.empty(), List.of(), Optional.empty(), Optional.empty()
            ));
        }

        @Test
        @SneakyThrows
        void neutral_page_is_shown_without_waiting_for_the_token_exchange() {
            val mockServer = newMockAuthServer();
            val tokenCalled = new CountDownLatch(1);
            val releaseToken = new CountDownLatch(1);
            mockServer.createContext("/v2/oauth/token", exchange -> {
                tokenCalled.countDown();
                try { releaseToken.await(10, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
                respond(exchange, 200, "application/json",
                    "{\"access_token\":\"eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJ1c2VyOSJ9.sig\",\"token_type\":\"Bearer\",\"expires_in\":3600,\"refresh_token\":\"refresh-token\"}");
            });
            mockServer.start();

            try {
                val future = startLogin(mockServer, "page-success-profile");
                val authorizeUrl = waitForAuthorizeUrl();
                assertThat(authorizeUrl).isNotNull();

                // The token endpoint is still blocked, yet the browser already has its page.
                assertThat(getBody(validCallbackUrl(authorizeUrl))).contains("You may close this page and return to the terminal");
                assertThat(tokenCalled.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(future).isNotDone();

                releaseToken.countDown();

                assertThat(future.get(10, TimeUnit.SECONDS)).isInstanceOf(LoginSuccess.class);
            } finally {
                releaseToken.countDown();
                mockServer.stop(0);
            }
        }

        @Test
        @SneakyThrows
        void token_exchange_failure_is_reported_in_the_terminal_not_the_page() {
            val mockServer = newMockAuthServer();
            mockServer.createContext("/v2/oauth/token", exchange -> respond(exchange, 400, "application/json",
                "{\"error\":\"invalid_grant\",\"error_description\":\"<b>bad</b>\"}"));
            mockServer.start();

            try {
                val future = startLogin(mockServer, "page-failure-profile");
                val authorizeUrl = waitForAuthorizeUrl();
                assertThat(authorizeUrl).isNotNull();

                assertThat(getBody(validCallbackUrl(authorizeUrl)))
                    .contains("You may close this page and return to the terminal")
                    .doesNotContain("invalid_grant")
                    .doesNotContain("<b>bad</b>");
                assertThat(future.get(10, TimeUnit.SECONDS)).isInstanceOf(LoginError.class);
            } finally {
                mockServer.stop(0);
            }
        }

        @Test
        @SneakyThrows
        void error_callback_shows_the_error_page_without_echoing_the_error() {
            val mockServer = newMockAuthServer();
            mockServer.start();

            try {
                val future = startLogin(mockServer, "page-denied-profile");
                val authorizeUrl = waitForAuthorizeUrl();
                assertThat(authorizeUrl).isNotNull();

                val page = getBody(callbackUrl(authorizeUrl,
                    "error=access_denied&error_description=" + URLEncoder.encode("nope <script>", StandardCharsets.UTF_8)
                        + "&iss=" + URLEncoder.encode(mockIssuer, StandardCharsets.UTF_8)));

                assertThat(page)
                    .contains("Login failed")
                    .doesNotContain("You may close this page")
                    .doesNotContain("nope")
                    .doesNotContain("<script>");
                assertThat(future.get(10, TimeUnit.SECONDS)).isInstanceOf(LoginError.class);
            } finally {
                mockServer.stop(0);
            }
        }

        @Test
        @SneakyThrows
        void a_stray_second_request_is_answered_at_once_and_the_first_callback_still_counts() {
            val mockServer = newMockAuthServer();
            val tokenCalled = new CountDownLatch(1);
            val releaseToken = new CountDownLatch(1);
            mockServer.createContext("/v2/oauth/token", exchange -> {
                tokenCalled.countDown();
                try { releaseToken.await(10, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
                respond(exchange, 200, "application/json",
                    "{\"access_token\":\"eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJ1c2VyMTAifQ.sig\",\"token_type\":\"Bearer\",\"expires_in\":3600,\"refresh_token\":\"refresh-token\"}");
            });
            mockServer.start();

            try {
                val future = startLogin(mockServer, "page-stray-profile");
                val authorizeUrl = waitForAuthorizeUrl();
                assertThat(authorizeUrl).isNotNull();

                getBody(validCallbackUrl(authorizeUrl));
                assertThat(tokenCalled.await(5, TimeUnit.SECONDS)).isTrue();

                assertThat(getBody(callbackUrl(authorizeUrl, "error=server_error&iss=" + URLEncoder.encode(mockIssuer, StandardCharsets.UTF_8)))).contains("Login failed");
                assertThat(future).isNotDone();

                releaseToken.countDown();

                assertThat(future.get(10, TimeUnit.SECONDS)).isInstanceOf(LoginSuccess.class);
            } finally {
                releaseToken.countDown();
                mockServer.stop(0);
            }
        }
    }

    // -----------------------------------------------------------------------------------------
    // Test – token endpoint returns error
    // -----------------------------------------------------------------------------------------

    @Nested
    class token_endpoint_error {

        @Test
        @SneakyThrows
        void returns_login_error_when_token_exchange_fails() {
            val mockTokenServer = newMockAuthServer();
            mockTokenServer.createContext("/v2/oauth/token", exchange -> {
                val resp = "{\"error\":\"invalid_grant\",\"error_description\":\"Code not found.\"}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(400, resp.length);
                try (val os = exchange.getResponseBody()) { os.write(resp); }
            });
            mockTokenServer.start();
            int mockPort = mockTokenServer.getAddress().getPort();

            try {
                val loginBaseUrl = "http://127.0.0.1:" + mockPort + "/v1/login";
                val future = startOperation(new LoginRequest(
                    Optional.of(loginBaseUrl),
                    Optional.of(ProfileName.mkUnsafe("tokenerr-profile")),
                    false, Optional.empty(), List.of(), Optional.empty(), Optional.empty()
                ));

                val authorizeUrl = waitForAuthorizeUrl();
                assertThat(authorizeUrl).isNotNull();
                val state = queryParam(authorizeUrl, "state");
                val callbackPort = portFrom(authorizeUrl);

                sendCallback(callbackPort, "fake-code", state);

                val result = future.get(10, TimeUnit.SECONDS);
                assertThat(result)
                    .asInstanceOf(InstanceOfAssertFactories.type(LoginError.class))
                    .satisfies(e -> {
                        assertThat(e.message()).containsIgnoringCase("invalid_grant");
                        assertThat(e.message()).contains("Code not found");
                    });
            } finally {
                mockTokenServer.stop(0);
            }
        }
    }

    // -----------------------------------------------------------------------------------------
    // Test – timeout / no callback
    // -----------------------------------------------------------------------------------------

    @Nested
    class timeout {

        @Test
        @SneakyThrows
        void returns_error_when_callback_arrives_with_no_code_and_no_state() {
            // We can't wait 300 s; instead simulate a callback with no useful params so the
            // operation unblocks and fails gracefully.
            val mockTokenServer = newMockAuthServer();
            mockTokenServer.createContext("/v2/oauth/token", exchange -> {
                exchange.sendResponseHeaders(500, 0);
                exchange.getResponseBody().close();
            });
            mockTokenServer.start();
            int mockPort = mockTokenServer.getAddress().getPort();

            try {
                val future = startOperation(new LoginRequest(
                    Optional.of("http://127.0.0.1:" + mockPort + "/v1/login"),
                    Optional.of(ProfileName.mkUnsafe("timeout-profile")),
                    false, Optional.empty(), List.of(), Optional.empty(), Optional.empty()
                ));

                val authorizeUrl = waitForAuthorizeUrl();
                assertThat(authorizeUrl).isNotNull();
                val callbackPort = portFrom(authorizeUrl);

                // Send callback with no code and a wrong state → latch released, then error path
                sendCallback(callbackPort, "", "WRONG-STATE");

                val result = future.get(10, TimeUnit.SECONDS);
                assertThat(result).isInstanceOf(LoginError.class);
            } finally {
                mockTokenServer.stop(0);
            }
        }
    }

    // -----------------------------------------------------------------------------------------
    // Test – profile_writing
    // -----------------------------------------------------------------------------------------

    @Nested
    class profile_writing {

        @Test
        @SneakyThrows
        void creates_profile_without_default_when_flag_is_false() {
            val fakeJwt = "eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJ1c2VyMiJ9.sig2";
            val fakeCode = "auth-code-xyz";

            val mockTokenServer = newMockAuthServer();
            mockTokenServer.createContext("/v2/oauth/token", exchange -> {
                val resp = ("{\"access_token\":\"" + fakeJwt + "\",\"token_type\":\"Bearer\",\"expires_in\":3600,\"refresh_token\":\"refresh-token\"}").getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, resp.length);
                try (val os = exchange.getResponseBody()) { os.write(resp); }
            });
            mockTokenServer.start();
            int mockPort = mockTokenServer.getAddress().getPort();

            try {
                val future = startOperation(new LoginRequest(
                    Optional.of("http://127.0.0.1:" + mockPort + "/v1/login"),
                    Optional.of(ProfileName.mkUnsafe("named-profile")),
                    false, Optional.empty(), List.of(), Optional.empty(), Optional.empty()
                ));

                val authorizeUrl = waitForAuthorizeUrl();
                assertThat(authorizeUrl).isNotNull();
                val state = queryParam(authorizeUrl, "state");
                val callbackPort = portFrom(authorizeUrl);

                sendCallback(callbackPort, fakeCode, state);

                val result = future.get(10, TimeUnit.SECONDS);
                assertThat(result)
                    .asInstanceOf(InstanceOfAssertFactories.type(LoginSuccess.class))
                    .satisfies(s -> {
                        assertThat(s.profileName()).isEqualTo(ProfileName.mkUnsafe("named-profile"));
                        assertThat(s.isDefault()).isFalse();
                    });

                val config = AstraConfig.readAstraConfigFile(ctx.get(), null, false);
                assertThat(config.profiles()).hasSize(1);
                assertThat(config.profiles().getFirst().nameOrDefault())
                    .isEqualTo(ProfileName.mkUnsafe("named-profile"));
            } finally {
                mockTokenServer.stop(0);
            }
        }
    }

    // -----------------------------------------------------------------------------------------
    // Test – the token response's Bearer JWT is the profile token
    // -----------------------------------------------------------------------------------------

    @Nested
    class profile_kinds {
        private static final String JWT = "eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJ1c2VyNCJ9.sig";
        private static final String NEW_JWT = "eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJ1c2VyNSJ9.sig";

        /** Runs a full login that answers the token exchange with {@code jwt}. */
        @SneakyThrows
        private LoginResult loginReturning(String profileName, String jwt) {
            val mockServer = newMockAuthServer();
            mockServer.createContext("/v2/oauth/token", exchange -> {
                val resp = ("{\"access_token\":\"" + jwt + "\",\"token_type\":\"Bearer\",\"expires_in\":3600,\"refresh_token\":\"refresh-token\"}").getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, resp.length);
                try (val os = exchange.getResponseBody()) { os.write(resp); }
            });
            mockServer.start();

            try {
                val future = startOperation(new LoginRequest(
                    Optional.of("http://127.0.0.1:" + mockServer.getAddress().getPort() + "/v1/login"),
                    Optional.of(ProfileName.mkUnsafe(profileName)),
                    false, Optional.empty(), List.of(), Optional.empty(), Optional.empty()
                ));

                val authorizeUrl = waitForAuthorizeUrl();
                assertThat(authorizeUrl).isNotNull();
                sendCallback(portFrom(authorizeUrl), "fake-code", queryParam(authorizeUrl, "state"));

                return future.get(10, TimeUnit.SECONDS);
            } finally {
                mockServer.stop(0);
            }
        }

        @Test
        @SneakyThrows
        void refuses_to_overwrite_a_profile_holding_an_astracs_token() {
            AstraConfig.readAstraConfigFile(ctx.get(), null, true).modify(modCtx ->
                modCtx.createProfile(ProfileName.mkUnsafe("work"), Fixtures.Token, AstraEnvironment.PROD)
            );

            val result = startOperation(new LoginRequest(
                Optional.of("http://127.0.0.1:1/v1/login"),
                Optional.of(ProfileName.mkUnsafe("work")),
                false, Optional.empty(), List.of(), Optional.empty(), Optional.empty()
            )).get(10, TimeUnit.SECONDS);

            assertThat(result)
                .asInstanceOf(InstanceOfAssertFactories.type(LoginError.class))
                .satisfies(e -> assertThat(e.message()).contains("different profile name"));

            val saved = AstraConfig.readAstraConfigFile(ctx.get(), null, false).lookupProfile(ProfileName.mkUnsafe("work")).orElseThrow();
            assertThat(saved.isSessionToken()).isFalse();
            assertThat(saved.token()).isEqualTo(Fixtures.Token);
        }

        @Test
        @SneakyThrows
        void refuses_to_overwrite_default_profile_holding_an_astracs_token_when_saving_as_default() {
            AstraConfig.readAstraConfigFile(ctx.get(), null, true).modify(modCtx ->
                modCtx.createProfile(ProfileName.mkUnsafe("default"), Fixtures.Token, AstraEnvironment.PROD)
            );

            val result = startOperation(new LoginRequest(
                Optional.of("http://127.0.0.1:1/v1/login"),
                Optional.of(ProfileName.mkUnsafe("work")),
                true, Optional.empty(), List.of(), Optional.empty(), Optional.empty()
            )).get(10, TimeUnit.SECONDS);

            assertThat(result)
                .asInstanceOf(InstanceOfAssertFactories.type(LoginError.class))
                .satisfies(e -> assertThat(e.message()).contains("--default"));

            val saved = AstraConfig.readAstraConfigFile(ctx.get(), null, false).lookupProfile(ProfileName.DEFAULT).orElseThrow();
            assertThat(saved.isSessionToken()).isFalse();
            assertThat(saved.token()).isEqualTo(Fixtures.Token);
        }

        @Test
        @SneakyThrows
        void allows_login_without_default_flag_when_default_holds_an_astracs_token() {
            AstraConfig.readAstraConfigFile(ctx.get(), null, true).modify(modCtx ->
                modCtx.createProfile(ProfileName.mkUnsafe("default"), Fixtures.Token, AstraEnvironment.PROD)
            );

            val mockServer = newMockAuthServer();
            mockServer.createContext("/v2/oauth/token", exchange -> respond(exchange, 200, "application/json",
                "{\"access_token\":\"" + JWT + "\",\"token_type\":\"Bearer\",\"expires_in\":3600,\"refresh_token\":\"refresh-token\"}"));
            mockServer.start();

            try {
                val future = startOperation(new LoginRequest(
                    Optional.of("http://127.0.0.1:" + mockServer.getAddress().getPort() + "/v1/login"),
                    Optional.of(ProfileName.mkUnsafe("work")),
                    false, Optional.empty(), List.of(), Optional.empty(), Optional.empty()
                ));

                val authorizeUrl = waitForAuthorizeUrl();
                assertThat(authorizeUrl).isNotNull();
                sendCallback(portFrom(authorizeUrl), "fake-code", queryParam(authorizeUrl, "state"));

                assertThat(future.get(10, TimeUnit.SECONDS)).isInstanceOf(LoginSuccess.class);

                val savedDefault = AstraConfig.readAstraConfigFile(ctx.get(), null, false).lookupProfile(ProfileName.DEFAULT).orElseThrow();
                assertThat(savedDefault.isSessionToken()).isFalse();
                assertThat(savedDefault.token()).isEqualTo(Fixtures.Token);

                val savedWork = AstraConfig.readAstraConfigFile(ctx.get(), null, false).lookupProfile(ProfileName.mkUnsafe("work")).orElseThrow();
                assertThat(savedWork.isSessionToken()).isTrue();
                assertThat(savedWork.token().unsafeUnwrap()).isEqualTo(JWT);
            } finally {
                mockServer.stop(0);
            }
        }

        @Test
        @SneakyThrows
        void allows_login_as_default_when_astracs_token_is_duplicated_in_another_profile() {
            AstraConfig.readAstraConfigFile(ctx.get(), null, true).modify(modCtx -> {
                modCtx.createProfile(ProfileName.mkUnsafe("default"), Fixtures.Token, AstraEnvironment.PROD);
                modCtx.createProfile(ProfileName.mkUnsafe("prod"), Fixtures.Token, AstraEnvironment.PROD);
            });

            val mockServer = newMockAuthServer();
            mockServer.createContext("/v2/oauth/token", exchange -> respond(exchange, 200, "application/json",
                "{\"access_token\":\"" + JWT + "\",\"token_type\":\"Bearer\",\"expires_in\":3600,\"refresh_token\":\"refresh-token\"}"));
            mockServer.start();

            try {
                val future = startOperation(new LoginRequest(
                    Optional.of("http://127.0.0.1:" + mockServer.getAddress().getPort() + "/v1/login"),
                    Optional.of(ProfileName.mkUnsafe("work")),
                    true, Optional.empty(), List.of(), Optional.empty(), Optional.empty()
                ));

                val authorizeUrl = waitForAuthorizeUrl();
                assertThat(authorizeUrl).isNotNull();
                sendCallback(portFrom(authorizeUrl), "fake-code", queryParam(authorizeUrl, "state"));

                assertThat(future.get(10, TimeUnit.SECONDS)).isInstanceOf(LoginSuccess.class);

                val savedDefault = AstraConfig.readAstraConfigFile(ctx.get(), null, false).lookupProfile(ProfileName.DEFAULT).orElseThrow();
                assertThat(savedDefault.isSessionToken()).isTrue();
                assertThat(savedDefault.token().unsafeUnwrap()).isEqualTo(JWT);

                val savedProd = AstraConfig.readAstraConfigFile(ctx.get(), null, false).lookupProfile(ProfileName.mkUnsafe("prod")).orElseThrow();
                assertThat(savedProd.isSessionToken()).isFalse();
                assertThat(savedProd.token()).isEqualTo(Fixtures.Token);
            } finally {
                mockServer.stop(0);
            }
        }

        @Test
        @SneakyThrows
        void writes_only_the_session_key_to_profile() {
            assertThat(loginReturning("plain", JWT)).isInstanceOf(LoginSuccess.class);

            val section = AstraConfig.readAstraConfigFile(ctx.get(), null, false).lookupSection("plain").orElseThrow();
            assertThat(section.lookupKey(AstraConfig.SESSION_TOKEN_KEY)).hasValue(JWT);
            assertThat(section.lookupKey(AstraConfig.TOKEN_KEY)).isEmpty();
        }

        @Test
        @SneakyThrows
        void stores_refresh_token_and_expiry_in_profile() {
            val mockServer = newMockAuthServer();
            mockServer.createContext("/v2/oauth/token", exchange -> {
                val resp = ("{\"access_token\":\"" + JWT + "\",\"token_type\":\"Bearer\",\"expires_in\":3600,\"refresh_token\":\"refresh-token-xyz\"}").getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, resp.length);
                try (val os = exchange.getResponseBody()) { os.write(resp); }
            });
            mockServer.start();

            try {
                val future = startOperation(new LoginRequest(
                    Optional.of("http://127.0.0.1:" + mockServer.getAddress().getPort() + "/v1/login"),
                    Optional.of(ProfileName.mkUnsafe("web-login-profile")),
                    false, Optional.empty(), List.of(), Optional.empty(), Optional.empty()
                ));

                val authorizeUrl = waitForAuthorizeUrl();
                assertThat(authorizeUrl).isNotNull();
                sendCallback(portFrom(authorizeUrl), "fake-code", queryParam(authorizeUrl, "state"));

                val result = future.get(10, TimeUnit.SECONDS);
                assertThat(result).isInstanceOf(LoginSuccess.class);

                val config = AstraConfig.readAstraConfigFile(ctx.get(), null, false);
                val webLogin = config.lookupWebLogin(ProfileName.mkUnsafe("web-login-profile"));
                assertThat(webLogin).isPresent();
                assertThat(webLogin.get().refreshToken()).isEqualTo(RefreshToken.mkUnsafe("refresh-token-xyz"));

                val section = config.lookupSection("web-login-profile").orElseThrow();
                assertThat(section.lookupKey(AstraConfig.SESSION_TOKEN_KEY)).hasValue(JWT);
                assertThat(section.lookupKey(AstraConfig.REFRESH_TOKEN_KEY)).hasValue("refresh-token-xyz");
                assertThat(section.lookupKey(AstraConfig.TOKEN_EXPIRES_AT_KEY)).isPresent();
            } finally {
                mockServer.stop(0);
            }
        }

        @Test
        @SneakyThrows
        void a_token_response_without_a_refresh_token_is_an_error_and_saves_nothing() {
            assertThat(loginWithTokenResponse("{\"access_token\":\"" + JWT + "\",\"token_type\":\"Bearer\",\"expires_in\":3600}"))
                .asInstanceOf(InstanceOfAssertFactories.type(LoginError.class))
                .satisfies(e -> assertThat(e.message()).contains("no refresh_token"));
            assertThat(AstraConfig.readAstraConfigFile(ctx.get(), null, false).lookupProfile(ProfileName.mkUnsafe("partial-profile"))).isEmpty();
        }

        @Test
        @SneakyThrows
        void a_token_response_without_expires_in_is_an_error_and_saves_nothing() {
            assertThat(loginWithTokenResponse("{\"access_token\":\"" + JWT + "\",\"token_type\":\"Bearer\",\"refresh_token\":\"refresh-token-xyz\"}"))
                .asInstanceOf(InstanceOfAssertFactories.type(LoginError.class))
                .satisfies(e -> assertThat(e.message()).contains("no expires_in"));
            assertThat(AstraConfig.readAstraConfigFile(ctx.get(), null, false).lookupProfile(ProfileName.mkUnsafe("partial-profile"))).isEmpty();
        }

        @SneakyThrows
        private LoginResult loginWithTokenResponse(String tokenResponse) {
            val mockServer = newMockAuthServer();
            mockServer.createContext("/v2/oauth/token", exchange -> {
                val resp = tokenResponse.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, resp.length);
                try (val os = exchange.getResponseBody()) { os.write(resp); }
            });
            mockServer.start();

            try {
                val future = startOperation(new LoginRequest(
                    Optional.of("http://127.0.0.1:" + mockServer.getAddress().getPort() + "/v1/login"),
                    Optional.of(ProfileName.mkUnsafe("partial-profile")),
                    false, Optional.empty(), List.of(), Optional.empty(), Optional.empty()
                ));

                val authorizeUrl = waitForAuthorizeUrl();
                assertThat(authorizeUrl).isNotNull();
                sendCallback(portFrom(authorizeUrl), "fake-code", queryParam(authorizeUrl, "state"));

                return future.get(10, TimeUnit.SECONDS);
            } finally {
                mockServer.stop(0);
            }
        }

        @Test
        @SneakyThrows
        void refreshes_an_existing_session_profile_in_place() {
            AstraConfig.readAstraConfigFile(ctx.get(), null, true).modify(modCtx ->
                modCtx.createWebProfile(ProfileName.mkUnsafe("work"), SessionToken.mkUnsafe(JWT), RefreshToken.mkUnsafe("refresh-0"), java.time.Instant.now().plusSeconds(3600), AstraEnvironment.PROD)
            );

            assertThat(loginReturning("work", NEW_JWT)).isInstanceOf(LoginSuccess.class);

            val saved = AstraConfig.readAstraConfigFile(ctx.get(), null, false).lookupProfile(ProfileName.mkUnsafe("work")).orElseThrow();
            assertThat(saved.isSessionToken()).isTrue();
            assertThat(saved.token().unsafeUnwrap()).isEqualTo(NEW_JWT);
        }
    }

    @Nested
    class stale_token_after_relogin {
        private static final String JWT_1 = "eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJ1c2VyMSJ9.sig1";
        private static final String JWT_2 = "eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJ1c2VyMiJ9.sig2";

        private int logins = 0;

        /** Runs one full login that answers the token exchange with {@code jwt} and {@code refreshToken}. */
        @SneakyThrows
        private void loginAs(String profileName, boolean setAsDefault, String jwt, String refreshToken) {
            val mockServer = newMockAuthServer();
            mockServer.createContext("/v2/oauth/token", exchange -> respond(exchange, 200, "application/json",
                "{\"access_token\":\"" + jwt + "\",\"token_type\":\"Bearer\",\"expires_in\":3600,\"refresh_token\":\"" + refreshToken + "\"}"));
            mockServer.start();

            try {
                val future = startOperation(new LoginRequest(
                    Optional.of("http://127.0.0.1:" + mockServer.getAddress().getPort() + "/v1/login"),
                    Optional.of(ProfileName.mkUnsafe(profileName)),
                    setAsDefault, Optional.empty(), List.of(), Optional.empty(), Optional.empty()
                ));

                val authorizeUrl = waitForAuthorizeUrl(logins++);
                assertThat(authorizeUrl).isNotNull();
                sendCallback(portFrom(authorizeUrl), "fake-code", queryParam(authorizeUrl, "state"));

                assertThat(future.get(10, TimeUnit.SECONDS)).isInstanceOf(LoginSuccess.class);
            } finally {
                mockServer.stop(0);
            }
        }

        private Optional<String> sessionTokenOf(String section) {
            return AstraConfig.readAstraConfigFile(ctx.get(), null, false).lookupSection(section).flatMap(s -> s.lookupKey(AstraConfig.SESSION_TOKEN_KEY));
        }

        @Test
        void relogin_under_the_same_name_without_default_flag_updates_the_default_copy_of_that_login() {
            loginAs("work", true, JWT_1, "refresh-1");
            assertThat(sessionTokenOf("default")).hasValue(JWT_1);

            loginAs("work", false, JWT_2, "refresh-2");

            assertThat(sessionTokenOf("work")).hasValue(JWT_2);
            assertThat(sessionTokenOf("default")).hasValue(JWT_2);

            val config = AstraConfig.readAstraConfigFile(ctx.get(), null, false);
            assertThat(config.lookupSection("default").flatMap(s -> s.lookupKey(AstraConfig.REFRESH_TOKEN_KEY))).hasValue("refresh-2");
        }

        @Test
        void relogin_under_a_different_name_replaces_default_and_leaves_the_other_login_alone() {
            loginAs("work", true, JWT_1, "refresh-1");

            loginAs("other", true, JWT_2, "refresh-2");

            assertThat(sessionTokenOf("default")).hasValue(JWT_2);
            assertThat(sessionTokenOf("other")).hasValue(JWT_2);
            assertThat(sessionTokenOf("work")).hasValue(JWT_1);
        }

        @Test
        void relogin_under_a_different_name_without_default_flag_leaves_the_other_login_alone() {
            loginAs("work", true, JWT_1, "refresh-1");

            loginAs("other", false, JWT_2, "refresh-2");

            assertThat(sessionTokenOf("default")).hasValue(JWT_1);
            assertThat(sessionTokenOf("work")).hasValue(JWT_1);
            assertThat(sessionTokenOf("other")).hasValue(JWT_2);
        }

        @Test
        void login_never_writes_both_token_keys_to_a_section() {
            loginAs("work", true, JWT_1, "refresh-1");
            loginAs("work", false, JWT_2, "refresh-2");

            val config = AstraConfig.readAstraConfigFile(ctx.get(), null, false);
            for (val name : new String[] { "work", "default" }) {
                assertThat(config.lookupSection(name).flatMap(s -> s.lookupKey(AstraConfig.TOKEN_KEY))).isEmpty();
            }
        }
    }

    @Nested
    class single_bearer_jwt {

        private static final String FAKE_JWT = "eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJ0ZXN0In0.sig";

        @Test
        @SneakyThrows
        void stores_the_token_response_jwt_as_the_profile_token() {
            val mockServer = newMockAuthServer();

            mockServer.createContext("/v2/oauth/token", exchange -> {
                val resp = ("{\"access_token\":\"" + FAKE_JWT + "\",\"token_type\":\"Bearer\",\"expires_in\":3600,\"refresh_token\":\"refresh-token\"}").getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, resp.length);
                try (val os = exchange.getResponseBody()) { os.write(resp); }
            });
            mockServer.start();

            try {
                val future = startOperation(new LoginRequest(
                    Optional.of("http://127.0.0.1:" + mockServer.getAddress().getPort() + "/v1/login"),
                    Optional.of(ProfileName.mkUnsafe("jwt-profile")),
                    true, Optional.empty(), List.of(), Optional.empty(), Optional.empty()
                ));

                val authorizeUrl = waitForAuthorizeUrl();
                assertThat(authorizeUrl).isNotNull();
                sendCallback(portFrom(authorizeUrl), "fake-code", queryParam(authorizeUrl, "state"));

                assertThat(future.get(10, TimeUnit.SECONDS)).isInstanceOf(LoginSuccess.class);
                val config = AstraConfig.readAstraConfigFile(ctx.get(), null, false);
                assertThat(config.lookupProfile(ProfileName.mkUnsafe("jwt-profile")))
                    .isPresent()
                    .get().satisfies(p -> assertThat(p.token().unsafeUnwrap()).isEqualTo(FAKE_JWT));
            } finally {
                mockServer.stop(0);
            }
        }
    }

    // -----------------------------------------------------------------------------------------
    // Test – the metadata document (RFC 8414) and the issuer check
    // -----------------------------------------------------------------------------------------

    @Nested
    class discovery {
        private static final String JWT = "eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJ1c2VyMSJ9.sig";
        private static final String OAUTH_WELL_KNOWN = "/.well-known/oauth-authorization-server";

        /**
         * A session service whose authorize and token endpoints sit under the {@code /session} path, while the issuer is
         * the host-only origin and the metadata is served at the root.
         */
        @SneakyThrows
        private HttpServer sessionServer() {
            val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/session" + AUTHORIZE_PATH, exchange -> {
                exchange.getResponseHeaders().set("Location", "https://portal.test.example/consent");
                respond(exchange, 302, "text/plain", "");
            });
            server.createContext("/session/token", exchange -> respond(exchange, 200, "application/json",
                "{\"access_token\":\"" + JWT + "\",\"token_type\":\"Bearer\",\"expires_in\":3600,\"refresh_token\":\"refresh-token\"}"));
            return server;
        }

        private static String base(HttpServer server) {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        private static String metadata(HttpServer server, String issuer, String tokenPath) {
            return "{\"issuer\":\"" + issuer + "\","
                + "\"authorization_endpoint\":\"" + base(server) + "/session" + AUTHORIZE_PATH + "\","
                + "\"token_endpoint\":\"" + base(server) + tokenPath + "\","
                + "\"code_challenge_methods_supported\":[\"S256\"]}";
        }

        private static void serve(HttpServer server, String path, String body) {
            server.createContext(path, exchange -> respond(exchange, 200, "application/json", body));
        }

        private Future<LoginResult> login(HttpServer server, String profile) {
            return startOperation(new LoginRequest(
                Optional.of(base(server) + "/session/v1/login"),
                Optional.of(ProfileName.mkUnsafe(profile)),
                false, Optional.empty(), List.of(), Optional.empty(), Optional.empty()
            ));
        }

        @SneakyThrows
        private void assertLoginSucceeds(HttpServer server, String profile) {
            val future = login(server, profile);
            val authorizeUrl = waitForAuthorizeUrl();
            assertThat(authorizeUrl).isNotNull();
            mockIssuer = base(server); // the authorize URL sits under /session, the issuer is the host-only origin
            sendCallback(portFrom(authorizeUrl), "fake-code", queryParam(authorizeUrl, "state"));
            assertThat(future.get(10, TimeUnit.SECONDS)).isInstanceOf(LoginSuccess.class);
        }

        @Test
        @SneakyThrows
        void the_metadata_is_read_from_the_root_and_the_token_endpoint_in_it_is_used() {
            val server = sessionServer();
            serve(server, OAUTH_WELL_KNOWN, metadata(server, base(server), "/session/token"));
            serve(server, "/session" + OAUTH_WELL_KNOWN, metadata(server, base(server) + "/session", "/session/not-served"));
            server.start();

            try {
                assertLoginSucceeds(server, "root-profile");
            } finally {
                server.stop(0);
            }
        }

        @Test
        @SneakyThrows
        void metadata_under_the_login_url_path_is_not_looked_up() {
            val server = sessionServer();
            serve(server, "/session" + OAUTH_WELL_KNOWN, metadata(server, base(server) + "/session", "/session/token"));
            server.start();

            try {
                assertThat(login(server, "path-only-profile").get(10, TimeUnit.SECONDS))
                    .asInstanceOf(InstanceOfAssertFactories.type(LoginError.class))
                    .satisfies(e -> assertThat(e.message())
                        .contains("no authorization server metadata at")
                        .doesNotContain("/session" + OAUTH_WELL_KNOWN));
            } finally {
                server.stop(0);
            }
        }

        @Test
        @SneakyThrows
        void a_document_whose_issuer_is_not_the_url_it_came_from_is_refused() {
            val server = sessionServer();
            serve(server, OAUTH_WELL_KNOWN, metadata(server, "https://elsewhere.example", "/session/token"));
            server.start();

            try {
                assertThat(login(server, "bad-issuer-profile").get(10, TimeUnit.SECONDS))
                    .asInstanceOf(InstanceOfAssertFactories.type(LoginError.class))
                    .satisfies(e -> assertThat(e.message())
                        .contains("names the issuer https://elsewhere.example")
                        .contains("not " + base(server)));
                assertThat(ctx.rawOutput().stream().map(TestCliContext.OutputLine::unwrap)).noneMatch(l -> l.contains("127.0.0.1:"));
            } finally {
                server.stop(0);
            }
        }

        @Test
        @SneakyThrows
        void an_issuer_that_only_differs_by_the_login_url_path_is_refused() {
            val server = sessionServer();
            serve(server, OAUTH_WELL_KNOWN, metadata(server, base(server) + "/session", "/session/token"));
            server.start();

            try {
                assertThat(login(server, "path-issuer-profile").get(10, TimeUnit.SECONDS))
                    .asInstanceOf(InstanceOfAssertFactories.type(LoginError.class))
                    .satisfies(e -> assertThat(e.message()).contains("refusing to use it"));
            } finally {
                server.stop(0);
            }
        }

        @Test
        @SneakyThrows
        void missing_metadata_names_the_url_that_was_read() {
            val server = sessionServer();
            server.start();

            try {
                assertThat(login(server, "no-metadata-profile").get(10, TimeUnit.SECONDS))
                    .asInstanceOf(InstanceOfAssertFactories.type(LoginError.class))
                    .satisfies(e -> assertThat(e.message())
                        .contains("no authorization server metadata at " + base(server) + OAUTH_WELL_KNOWN + " (HTTP 404)"));
            } finally {
                server.stop(0);
            }
        }
    }

    // -----------------------------------------------------------------------------------------
    // Test – discovered endpoints must be https and on the issuer
    // -----------------------------------------------------------------------------------------

    @Nested
    class endpoint_checks {
        /** Logs in against a server whose metadata names the given endpoints; {@code {base}} stands for the server's own origin. */
        @SneakyThrows
        private LoginResult loginWithEndpoints(String authorizeEndpoint, String tokenEndpoint, String revocationEndpoint) {
            val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            val base = "http://127.0.0.1:" + server.getAddress().getPort();
            server.createContext("/.well-known/oauth-authorization-server", exchange -> respond(exchange, 200, "application/json",
                ("{\"issuer\":\"{base}\",\"authorization_endpoint\":\"" + authorizeEndpoint + "\",\"token_endpoint\":\"" + tokenEndpoint + "\","
                    + "\"revocation_endpoint\":\"" + revocationEndpoint + "\",\"code_challenge_methods_supported\":[\"S256\"]}").replace("{base}", base)));
            server.start();

            try {
                return startOperation(new LoginRequest(
                    Optional.of(base + "/v1/login"),
                    Optional.of(ProfileName.mkUnsafe("endpoint-profile")),
                    false, Optional.empty(), List.of(), Optional.empty(), Optional.empty()
                )).get(10, TimeUnit.SECONDS);
            } finally {
                server.stop(0);
            }
        }

        @Test
        void an_authorization_endpoint_on_another_host_is_refused() {
            assertThat(loginWithEndpoints("https://other.example/authorize", "{base}/token", "{base}/revoke"))
                .asInstanceOf(InstanceOfAssertFactories.type(LoginError.class))
                .satisfies(e -> assertThat(e.message()).contains("authorization_endpoint").contains("is not on the issuer"));
        }

        @Test
        void a_token_endpoint_on_another_host_is_refused() {
            assertThat(loginWithEndpoints("{base}/authorize", "https://other.example/token", "{base}/revoke"))
                .asInstanceOf(InstanceOfAssertFactories.type(LoginError.class))
                .satisfies(e -> assertThat(e.message()).contains("token_endpoint").contains("is not on the issuer"));
        }

        @Test
        void a_revocation_endpoint_on_another_host_is_refused() {
            assertThat(loginWithEndpoints("{base}/authorize", "{base}/token", "https://other.example/revoke"))
                .asInstanceOf(InstanceOfAssertFactories.type(LoginError.class))
                .satisfies(e -> assertThat(e.message()).contains("revocation_endpoint").contains("is not on the issuer"));
        }

        @Test
        void an_endpoint_that_is_not_a_url_is_refused() {
            assertThat(loginWithEndpoints("{base}/authorize", "not a url", "{base}/revoke"))
                .asInstanceOf(InstanceOfAssertFactories.type(LoginError.class))
                .satisfies(e -> assertThat(e.message()).contains("token_endpoint"));
        }

        @Test
        @SneakyThrows
        void a_login_url_that_is_plain_http_on_a_remote_host_is_refused() {
            val result = startOperation(new LoginRequest(
                Optional.of("http://login.example.test/v1/login"),
                Optional.of(ProfileName.mkUnsafe("http-profile")),
                false, Optional.empty(), List.of(), Optional.empty(), Optional.empty()
            )).get(10, TimeUnit.SECONDS);

            assertThat(result)
                .asInstanceOf(InstanceOfAssertFactories.type(LoginError.class))
                .satisfies(e -> assertThat(e.message()).contains("must use https"));
        }
    }

    // -----------------------------------------------------------------------------------------
    // Test – what happens to the tokens when the profile cannot be saved, or the profile changed during the login
    // -----------------------------------------------------------------------------------------

    @Nested
    class save_failures {
        private static final String JWT = "eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJ1c2VyMSJ9.sig";

        @Test
        @SneakyThrows
        void the_issued_refresh_token_is_revoked_when_the_profile_cannot_be_saved() {
            val revokeBody = new java.util.concurrent.atomic.AtomicReference<String>();
            val mockServer = newMockAuthServer();
            mockServer.createContext("/v2/oauth/revoke", exchange -> {
                revokeBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                respond(exchange, 200, "application/json", "{}");
            });
            mockServer.createContext("/v2/oauth/token", exchange -> {
                // The CLI has read the config by now. A directory that is not empty cannot be replaced by the save.
                val rcFile = AstraConfig.resolveDefaultAstraConfigFile(ctx.get());
                Files.delete(rcFile);
                Files.createDirectory(rcFile);
                Files.writeString(rcFile.resolve("keep"), "x");
                respond(exchange, 200, "application/json",
                    "{\"access_token\":\"" + JWT + "\",\"token_type\":\"Bearer\",\"expires_in\":3600,\"refresh_token\":\"refresh-1\"}");
            });
            mockServer.start();

            try {
                val future = startOperation(new LoginRequest(
                    Optional.of("http://127.0.0.1:" + mockServer.getAddress().getPort() + "/v1/login"),
                    Optional.of(ProfileName.mkUnsafe("unsaved-profile")),
                    false, Optional.empty(), List.of(), Optional.empty(), Optional.empty()
                ));
                val authorizeUrl = waitForAuthorizeUrl();
                assertThat(authorizeUrl).isNotNull();
                sendCallback(portFrom(authorizeUrl), "fake-code", queryParam(authorizeUrl, "state"));

                assertThatThrownBy(() -> future.get(10, TimeUnit.SECONDS)).hasCauseInstanceOf(AstraConfigFileException.class);
                assertThat(HttpUtils.formDecode(revokeBody.get())).containsEntry("token", "refresh-1").containsEntry("client_id", "astra-cli");
            } finally {
                mockServer.stop(0);
            }
        }

        @Test
        @SneakyThrows
        void a_profile_that_became_an_astracs_profile_during_the_browser_step_is_not_overwritten() {
            val tokenEndpointCalled = new java.util.concurrent.atomic.AtomicBoolean();
            val mockServer = newMockAuthServer();
            mockServer.createContext("/v2/oauth/token", exchange -> {
                tokenEndpointCalled.set(true);
                respond(exchange, 200, "application/json", "{\"access_token\":\"" + JWT + "\",\"token_type\":\"Bearer\"}");
            });
            mockServer.start();

            try {
                val future = startOperation(new LoginRequest(
                    Optional.of("http://127.0.0.1:" + mockServer.getAddress().getPort() + "/v1/login"),
                    Optional.of(ProfileName.mkUnsafe("late")),
                    false, Optional.empty(), List.of(), Optional.empty(), Optional.empty()
                ));
                val authorizeUrl = waitForAuthorizeUrl();
                assertThat(authorizeUrl).isNotNull();

                AstraConfig.readAstraConfigFile(ctx.get(), null, false).modify(modCtx ->
                    modCtx.createProfile(ProfileName.mkUnsafe("late"), Fixtures.Token, AstraEnvironment.PROD)
                );
                sendCallback(portFrom(authorizeUrl), "fake-code", queryParam(authorizeUrl, "state"));

                assertThat(future.get(10, TimeUnit.SECONDS))
                    .asInstanceOf(InstanceOfAssertFactories.type(LoginError.class))
                    .satisfies(e -> assertThat(e.message()).contains("different profile name"));
                assertThat(tokenEndpointCalled).isFalse();
                assertThat(AstraConfig.readAstraConfigFile(ctx.get(), null, false).lookupProfile(ProfileName.mkUnsafe("late")).orElseThrow().isSessionToken()).isFalse();
            } finally {
                mockServer.stop(0);
            }
        }
    }

    @Nested
    class profile_name_and_default_handling {
        private static final String JWT = "eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJ1c2VyNCJ9.sig";

        @Test
        @SneakyThrows
        void no_name_when_no_default_exists_creates_default_profile() {
            val mockServer = newMockAuthServer();
            mockServer.createContext("/v2/oauth/token", exchange -> respond(exchange, 200, "application/json",
                "{\"access_token\":\"" + JWT + "\",\"token_type\":\"Bearer\",\"expires_in\":3600,\"refresh_token\":\"refresh-token\"}"));
            mockServer.start();

            try {
                val future = startOperation(new LoginRequest(
                    Optional.of("http://127.0.0.1:" + mockServer.getAddress().getPort() + "/v1/login"),
                    Optional.empty(),
                    false, Optional.empty(), List.of(), Optional.empty(), Optional.empty()
                ));

                val authorizeUrl = waitForAuthorizeUrl();
                assertThat(authorizeUrl).isNotNull();
                sendCallback(portFrom(authorizeUrl), "fake-code", queryParam(authorizeUrl, "state"));

                val result = future.get(10, TimeUnit.SECONDS);
                assertThat(result).isInstanceOf(LoginSuccess.class);
                val success = (LoginSuccess) result;
                assertThat(success.profileName()).isEqualTo(ProfileName.DEFAULT);
                assertThat(success.isDefault()).isTrue();

                val config = AstraConfig.readAstraConfigFile(ctx.get(), null, false);
                val saved = config.lookupProfile(ProfileName.DEFAULT).orElseThrow();
                assertThat(saved.isSessionToken()).isTrue();
                assertThat(saved.token().unsafeUnwrap()).isEqualTo(JWT);
            } finally {
                mockServer.stop(0);
            }
        }

        /** Logs in without a profile name against a token response that names the org. */
        @SneakyThrows
        private LoginSuccess loginToOrg(String orgName) {
            val mockServer = newMockAuthServer();
            mockServer.createContext("/v2/oauth/token", exchange -> respond(exchange, 200, "application/json",
                "{\"access_token\":\"" + JWT + "\",\"token_type\":\"Bearer\",\"expires_in\":3600,\"refresh_token\":\"refresh-token\",\"org_name\":\"" + orgName + "\"}"));
            mockServer.start();

            try {
                val future = startOperation(new LoginRequest(
                    Optional.of("http://127.0.0.1:" + mockServer.getAddress().getPort() + "/v1/login"),
                    Optional.empty(),
                    false, Optional.empty(), List.of(), Optional.empty(), Optional.empty()
                ));
                val authorizeUrl = waitForAuthorizeUrl();
                assertThat(authorizeUrl).isNotNull();
                sendCallback(portFrom(authorizeUrl), "fake-code", queryParam(authorizeUrl, "state"));
                return (LoginSuccess) future.get(10, TimeUnit.SECONDS);
            } finally {
                mockServer.stop(0);
            }
        }

        @Test
        void no_name_uses_the_org_name_and_makes_it_the_default() {
            val success = loginToOrg("My Org");

            assertThat(success.profileName()).isEqualTo(ProfileName.mkUnsafe("My Org"));
            assertThat(success.isDefault()).isTrue();
            val config = AstraConfig.readAstraConfigFile(ctx.get(), null, false);
            assertThat(config.lookupProfile(ProfileName.mkUnsafe("My Org")).orElseThrow().token().unsafeUnwrap()).isEqualTo(JWT);
            assertThat(config.lookupProfile(ProfileName.DEFAULT).orElseThrow().token().unsafeUnwrap()).isEqualTo(JWT);
        }

        @Test
        void an_org_name_held_by_an_astracs_profile_falls_back_to_default() {
            AstraConfig.readAstraConfigFile(ctx.get(), null, true).modify(modCtx ->
                modCtx.createProfile(ProfileName.mkUnsafe("taken"), Fixtures.Token, AstraEnvironment.PROD)
            );

            assertThat(loginToOrg("taken").profileName()).isEqualTo(ProfileName.DEFAULT);
            assertThat(AstraConfig.readAstraConfigFile(ctx.get(), null, false).lookupProfile(ProfileName.mkUnsafe("taken")).orElseThrow().isSessionToken()).isFalse();
        }

        private int logins = 0;
        private final java.util.concurrent.atomic.AtomicReference<String> revoked = new java.util.concurrent.atomic.AtomicReference<>();

        private static String orgJwt(String orgId, String subject) {
            val payload = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(("{\"org\":\"" + orgId + "\",\"sub\":\"" + subject + "\"}").getBytes(StandardCharsets.UTF_8));
            return "eyJhbGciOiJSUzI1NiJ9." + payload + ".sig";
        }

        /** Logs in without a profile name; {@code orgName} is left out of the token response when null. */
        @SneakyThrows
        private LoginResult loginWithoutName(String jwt, String orgName) {
            val mockServer = newMockAuthServer();
            mockServer.createContext("/v2/oauth/token", exchange -> respond(exchange, 200, "application/json",
                "{\"access_token\":\"" + jwt + "\",\"token_type\":\"Bearer\",\"expires_in\":3600,\"refresh_token\":\"refresh-" + jwt + "\""
                    + (orgName == null ? "" : ",\"org_name\":\"" + orgName + "\"") + "}"));
            mockServer.createContext("/v2/oauth/revoke", exchange -> {
                revoked.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                respond(exchange, 200, "application/json", "{}");
            });
            mockServer.start();

            try {
                val future = startOperation(new LoginRequest(
                    Optional.of("http://127.0.0.1:" + mockServer.getAddress().getPort() + "/v1/login"),
                    Optional.empty(),
                    false, Optional.empty(), List.of(), Optional.empty(), Optional.empty()
                ));
                val authorizeUrl = waitForAuthorizeUrl(logins++);
                assertThat(authorizeUrl).isNotNull();
                sendCallback(portFrom(authorizeUrl), "fake-code", queryParam(authorizeUrl, "state"));
                return future.get(10, TimeUnit.SECONDS);
            } finally {
                mockServer.stop(0);
            }
        }

        private void saveLogin(String name, String jwt, AstraEnvironment env) {
            AstraConfig.readAstraConfigFile(ctx.get(), null, true).modify(modCtx ->
                modCtx.createWebProfile(ProfileName.mkUnsafe(name), SessionToken.mkUnsafe(jwt), RefreshToken.mkUnsafe("refresh-" + name), java.time.Instant.now().minusSeconds(60), env)
            );
        }

        private Optional<String> tokenOf(String name) {
            return AstraConfig.readAstraConfigFile(ctx.get(), null, false).lookupProfile(ProfileName.mkUnsafe(name)).map(p -> p.token().unsafeUnwrap());
        }

        private static void assertSavedTo(LoginResult result, String name, boolean isDefault) {
            assertThat(result)
                .asInstanceOf(InstanceOfAssertFactories.type(LoginSuccess.class))
                .satisfies(s -> {
                    assertThat(s.profileName()).isEqualTo(ProfileName.mkUnsafe(name));
                    assertThat(s.isDefault()).isEqualTo(isDefault);
                });
        }

        @Test
        void a_renamed_profile_is_updated_on_the_next_login_without_a_name() {
            loginWithoutName(orgJwt("org-1", "first"), "My Org");
            AstraConfig.readAstraConfigFile(ctx.get(), null, false).modify(modCtx ->
                modCtx.renameProfile(ProfileName.mkUnsafe("My Org"), ProfileName.mkUnsafe("mine"))
            );

            val jwt = orgJwt("org-1", "second");
            assertSavedTo(loginWithoutName(jwt, "My Org"), "mine", true);

            assertThat(tokenOf("mine")).hasValue(jwt);
            assertThat(tokenOf("default")).hasValue(jwt);
            assertThat(tokenOf("My Org")).isEmpty();
        }

        @Test
        void a_new_org_gets_a_profile_named_after_it_when_a_default_exists() {
            val oldJwt = orgJwt("org-1", "first");
            saveLogin("default", oldJwt, AstraEnvironment.PROD);

            val jwt = orgJwt("org-2", "second");
            assertSavedTo(loginWithoutName(jwt, "Other Org"), "Other Org", false);

            assertThat(tokenOf("Other Org")).hasValue(jwt);
            assertThat(tokenOf("default")).hasValue(oldJwt);
        }

        @Test
        void a_default_login_for_the_same_org_is_updated() {
            saveLogin("default", orgJwt("org-1", "first"), AstraEnvironment.PROD);

            val jwt = orgJwt("org-1", "second");
            assertSavedTo(loginWithoutName(jwt, "My Org"), "default", true);

            assertThat(tokenOf("default")).hasValue(jwt);
            assertThat(tokenOf("My Org")).isEmpty();
        }

        @Test
        void a_login_to_the_same_org_in_another_environment_is_left_alone() {
            val devJwt = orgJwt("org-1", "first");
            saveLogin("dev", devJwt, AstraEnvironment.DEV);

            assertSavedTo(loginWithoutName(orgJwt("org-1", "second"), "My Org"), "My Org", true);

            assertThat(tokenOf("dev")).hasValue(devJwt);
        }

        @Test
        void of_several_logins_to_the_org_the_one_default_is_a_copy_of_is_updated() {
            val otherJwt = orgJwt("org-1", "other");
            saveLogin("a", otherJwt, AstraEnvironment.PROD);
            saveLogin("b", orgJwt("org-1", "b"), AstraEnvironment.PROD);
            AstraConfig.readAstraConfigFile(ctx.get(), null, false).modify(modCtx -> modCtx.setDefault(ProfileName.mkUnsafe("b")));

            val jwt = orgJwt("org-1", "new");
            assertSavedTo(loginWithoutName(jwt, null), "b", true);

            assertThat(tokenOf("b")).hasValue(jwt);
            assertThat(tokenOf("default")).hasValue(jwt);
            assertThat(tokenOf("a")).hasValue(otherJwt);
        }

        @Test
        void without_an_org_name_and_with_another_orgs_default_a_name_is_asked_for_and_the_token_is_revoked() {
            val oldJwt = orgJwt("org-1", "first");
            saveLogin("default", oldJwt, AstraEnvironment.PROD);
            val jwt = orgJwt("org-2", "second");

            assertThat(loginWithoutName(jwt, null))
                .asInstanceOf(InstanceOfAssertFactories.type(LoginError.class))
                .satisfies(e -> {
                    assertThat(e.exitCode()).isEqualTo(com.dtsx.astra.cli.core.output.ExitCode.VALIDATION_ISSUE);
                    assertThat(e.message()).contains("provide a profile name");
                    assertThat(e.hints().getFirst().command()).contains("config login <profile>");
                });

            assertThat(HttpUtils.formDecode(revoked.get())).containsEntry("token", "refresh-" + jwt);
            assertThat(tokenOf("default")).hasValue(oldJwt);
            assertThat(AstraConfig.readAstraConfigFile(ctx.get(), null, false).profiles()).hasSize(1);
        }

        @Test
        void an_astracs_default_profile_does_not_block_a_login_without_a_name() {
            AstraConfig.readAstraConfigFile(ctx.get(), null, true).modify(modCtx ->
                modCtx.createProfile(ProfileName.DEFAULT, Fixtures.Token, AstraEnvironment.PROD)
            );

            assertSavedTo(loginWithoutName(orgJwt("org-1", "first"), "My Org"), "My Org", false);

            assertThat(tokenOf("default")).hasValue(Fixtures.Token.unsafeUnwrap());
        }

        @Test
        @SneakyThrows
        void default_flag_with_an_astracs_default_profile_fails_before_the_browser_step() {
            AstraConfig.readAstraConfigFile(ctx.get(), null, true).modify(modCtx ->
                modCtx.createProfile(ProfileName.DEFAULT, Fixtures.Token, AstraEnvironment.PROD)
            );

            // Using an invalid URL to ensure it never attempts discovery or starts the browser flow
            val result = new LoginOperation(ctx.get(), new WebLoginGatewayImpl(ctx.get()), new LoginRequest(
                Optional.of("http://127.0.0.1:1/v1/login"),
                Optional.empty(),
                true, Optional.empty(), List.of(), Optional.empty(), Optional.empty()
            ), url -> {
                throw new AssertionError("Browser must not be opened");
            }).execute();

            assertThat(result)
                .asInstanceOf(InstanceOfAssertFactories.type(LoginError.class))
                .satisfies(e -> assertThat(e.message()).contains("--default"));
            assertThat(tokenOf("default")).hasValue(Fixtures.Token.unsafeUnwrap());
        }

        @Test
        @SneakyThrows
        void named_profile_without_default_creates_only_named_profile_and_leaves_default_untouched() {
            AstraConfig.readAstraConfigFile(ctx.get(), null, true).modify(modCtx ->
                modCtx.createProfile(ProfileName.DEFAULT, Fixtures.Token, AstraEnvironment.PROD)
            );

            val mockServer = newMockAuthServer();
            mockServer.createContext("/v2/oauth/token", exchange -> respond(exchange, 200, "application/json",
                "{\"access_token\":\"" + JWT + "\",\"token_type\":\"Bearer\",\"expires_in\":3600,\"refresh_token\":\"refresh-token\"}"));
            mockServer.start();

            try {
                val future = startOperation(new LoginRequest(
                    Optional.of("http://127.0.0.1:" + mockServer.getAddress().getPort() + "/v1/login"),
                    Optional.of(ProfileName.mkUnsafe("work")),
                    false, Optional.empty(), List.of(), Optional.empty(), Optional.empty()
                ));

                val authorizeUrl = waitForAuthorizeUrl();
                assertThat(authorizeUrl).isNotNull();
                sendCallback(portFrom(authorizeUrl), "fake-code", queryParam(authorizeUrl, "state"));

                val result = future.get(10, TimeUnit.SECONDS);
                assertThat(result).isInstanceOf(LoginSuccess.class);
                val success = (LoginSuccess) result;
                assertThat(success.profileName()).isEqualTo(ProfileName.mkUnsafe("work"));
                assertThat(success.isDefault()).isFalse();

                val config = AstraConfig.readAstraConfigFile(ctx.get(), null, false);
                // default profile untouched
                val savedDefault = config.lookupProfile(ProfileName.DEFAULT).orElseThrow();
                assertThat(savedDefault.isSessionToken()).isFalse();
                assertThat(savedDefault.token()).isEqualTo(Fixtures.Token);

                // work profile created
                val savedWork = config.lookupProfile(ProfileName.mkUnsafe("work")).orElseThrow();
                assertThat(savedWork.isSessionToken()).isTrue();
                assertThat(savedWork.token().unsafeUnwrap()).isEqualTo(JWT);
            } finally {
                mockServer.stop(0);
            }
        }

        @Test
        @SneakyThrows
        void named_profile_with_default_sets_copy_to_default() {
            val mockServer = newMockAuthServer();
            mockServer.createContext("/v2/oauth/token", exchange -> respond(exchange, 200, "application/json",
                "{\"access_token\":\"" + JWT + "\",\"token_type\":\"Bearer\",\"expires_in\":3600,\"refresh_token\":\"refresh-token\"}"));
            mockServer.start();

            try {
                val future = startOperation(new LoginRequest(
                    Optional.of("http://127.0.0.1:" + mockServer.getAddress().getPort() + "/v1/login"),
                    Optional.of(ProfileName.mkUnsafe("work")),
                    true, Optional.empty(), List.of(), Optional.empty(), Optional.empty()
                ));

                val authorizeUrl = waitForAuthorizeUrl();
                assertThat(authorizeUrl).isNotNull();
                sendCallback(portFrom(authorizeUrl), "fake-code", queryParam(authorizeUrl, "state"));

                val result = future.get(10, TimeUnit.SECONDS);
                assertThat(result).isInstanceOf(LoginSuccess.class);
                val success = (LoginSuccess) result;
                assertThat(success.profileName()).isEqualTo(ProfileName.mkUnsafe("work"));
                assertThat(success.isDefault()).isTrue();

                val config = AstraConfig.readAstraConfigFile(ctx.get(), null, false);
                val savedWork = config.lookupProfile(ProfileName.mkUnsafe("work")).orElseThrow();
                assertThat(savedWork.token().unsafeUnwrap()).isEqualTo(JWT);

                val savedDefault = config.lookupProfile(ProfileName.DEFAULT).orElseThrow();
                assertThat(savedDefault.token().unsafeUnwrap()).isEqualTo(JWT);
            } finally {
                mockServer.stop(0);
            }
        }

        @Test
        @SneakyThrows
        void explicit_name_default_creates_default_profile_without_self_copy() {
            val mockServer = newMockAuthServer();
            mockServer.createContext("/v2/oauth/token", exchange -> respond(exchange, 200, "application/json",
                "{\"access_token\":\"" + JWT + "\",\"token_type\":\"Bearer\",\"expires_in\":3600,\"refresh_token\":\"refresh-token\"}"));
            mockServer.start();

            try {
                val future = startOperation(new LoginRequest(
                    Optional.of("http://127.0.0.1:" + mockServer.getAddress().getPort() + "/v1/login"),
                    Optional.of(ProfileName.DEFAULT),
                    true, Optional.empty(), List.of(), Optional.empty(), Optional.empty()
                ));

                val authorizeUrl = waitForAuthorizeUrl();
                assertThat(authorizeUrl).isNotNull();
                sendCallback(portFrom(authorizeUrl), "fake-code", queryParam(authorizeUrl, "state"));

                val result = future.get(10, TimeUnit.SECONDS);
                assertThat(result).isInstanceOf(LoginSuccess.class);
                val success = (LoginSuccess) result;
                assertThat(success.profileName()).isEqualTo(ProfileName.DEFAULT);
                assertThat(success.isDefault()).isTrue();

                val config = AstraConfig.readAstraConfigFile(ctx.get(), null, false);
                val savedDefault = config.lookupProfile(ProfileName.DEFAULT).orElseThrow();
                assertThat(savedDefault.token().unsafeUnwrap()).isEqualTo(JWT);
            } finally {
                mockServer.stop(0);
            }
        }

        @Test
        @SneakyThrows
        void plain_default_login_with_default_flag_does_not_corrupt_profile() {
            val mockServer = newMockAuthServer();
            mockServer.createContext("/v2/oauth/token", exchange -> respond(exchange, 200, "application/json",
                "{\"access_token\":\"" + JWT + "\",\"token_type\":\"Bearer\",\"expires_in\":3600,\"refresh_token\":\"refresh-token\"}"));
            mockServer.start();

            try {
                val future = startOperation(new LoginRequest(
                    Optional.of("http://127.0.0.1:" + mockServer.getAddress().getPort() + "/v1/login"),
                    Optional.empty(),
                    true, Optional.empty(), List.of(), Optional.empty(), Optional.empty()
                ));

                val authorizeUrl = waitForAuthorizeUrl();
                assertThat(authorizeUrl).isNotNull();
                sendCallback(portFrom(authorizeUrl), "fake-code", queryParam(authorizeUrl, "state"));

                val result = future.get(10, TimeUnit.SECONDS);
                assertThat(result).isInstanceOf(LoginSuccess.class);
                val success = (LoginSuccess) result;
                assertThat(success.profileName()).isEqualTo(ProfileName.DEFAULT);
                assertThat(success.isDefault()).isTrue();

                val config = AstraConfig.readAstraConfigFile(ctx.get(), null, false);
                val savedDefault = config.lookupProfile(ProfileName.DEFAULT).orElseThrow();
                assertThat(savedDefault.token().unsafeUnwrap()).isEqualTo(JWT);
            } finally {
                mockServer.stop(0);
            }
        }
    }

    // -----------------------------------------------------------------------------------------
    // Test – the grant stored with the profile
    // -----------------------------------------------------------------------------------------

    @Nested
    class stored_grant {
        private static final String DB = "https://1e609420-3120-499d-bc90-60af90190ef5-us-east-2.apps.astra.datastax.com";

        private static String jwtWithClaims(String claimsJson) {
            return "eyJhbGciOiJSUzI1NiJ9."
                + Base64.getUrlEncoder().withoutPadding().encodeToString(claimsJson.getBytes(StandardCharsets.UTF_8))
                + ".sig";
        }

        /** Runs a full login whose token response is {@code tokenResponseJson}; returns the base URL of the mock server. */
        @SneakyThrows
        private String loginReturning(LoginRequestFactory requestFactory, String tokenResponseJson) {
            val mockServer = newMockAuthServer();
            mockServer.createContext("/v2/oauth/token", exchange -> respond(exchange, 200, "application/json", tokenResponseJson));
            mockServer.start();
            val base = "http://127.0.0.1:" + mockServer.getAddress().getPort();

            try {
                val future = startOperation(requestFactory.make(base + "/v1/login"));
                val authorizeUrl = waitForAuthorizeUrl();
                assertThat(authorizeUrl).isNotNull();
                sendCallback(portFrom(authorizeUrl), "fake-code", queryParam(authorizeUrl, "state"));
                assertThat(future.get(10, TimeUnit.SECONDS)).isInstanceOf(LoginOperation.LoginSuccess.class);
            } finally {
                mockServer.stop(0);
            }
            return base;
        }

        private interface LoginRequestFactory {
            LoginRequest make(String loginUrl);
        }

        @Test
        void records_what_was_requested_what_was_returned_and_the_endpoints() {
            val jwt = jwtWithClaims("{\"aud\":[\"https://other.example/api\"],\"scp\":[\"astra:db:read\"],\"scope\":\"astra:db:read:1e609420\"}");

            val base = loginReturning(
                url -> new LoginRequest(
                    Optional.of(url), Optional.of(ProfileName.mkUnsafe("grant-profile")), false,
                    Optional.empty(), List.of(DB), Optional.of("astra:db:read astra:devops:db:read"), Optional.empty()
                ),
                "{\"access_token\":\"" + jwt + "\",\"token_type\":\"Bearer\",\"expires_in\":3600,\"refresh_token\":\"refresh-1\"}"
            );

            val config = AstraConfig.readAstraConfigFile(ctx.get(), null, false);
            val section = config.lookupSection("grant-profile").orElseThrow();
            assertThat(section.lookupKey(AstraConfig.GRANT_REQUESTED_SCOPE_KEY)).hasValue("astra:db:read astra:devops:db:read");
            assertThat(section.lookupKey(AstraConfig.GRANT_REQUESTED_RESOURCE_KEY)).hasValue(DB);
            assertThat(section.lookupKey(AstraConfig.GRANT_SCOPE_KEY)).hasValue("astra:db:read");
            assertThat(section.lookupKey(AstraConfig.GRANT_AUD_KEY)).hasValue("https://other.example/api");
            assertThat(section.lookupKey(AstraConfig.GRANT_AUTHORIZE_ENDPOINT_KEY)).hasValue(base + "/v2/oauth/authorize");
            assertThat(section.lookupKey(AstraConfig.GRANT_TOKEN_ENDPOINT_KEY)).hasValue(base + "/v2/oauth/token");
            assertThat(section.lookupKey(AstraConfig.GRANT_REVOKE_ENDPOINT_KEY)).hasValue(base + "/v2/oauth/revoke");

            assertThat(config.lookupLoginGrant(ProfileName.mkUnsafe("grant-profile"))).hasValueSatisfying(grant -> {
                assertThat(grant.requestedResources()).containsExactly(DB);
                assertThat(grant.aud()).containsExactly("https://other.example/api");
                assertThat(grant.aud()).doesNotContain(DB);
            });
        }

        @Test
        void falls_back_to_the_token_response_scope_and_leaves_unrequested_fields_empty() {
            val jwt = jwtWithClaims("{\"sub\":\"user1\"}");

            loginReturning(
                url -> new LoginRequest(Optional.of(url), Optional.of(ProfileName.mkUnsafe("bare-grant-profile")), false, Optional.empty(), List.of(), Optional.empty(), Optional.empty()),
                "{\"access_token\":\"" + jwt + "\",\"token_type\":\"Bearer\",\"expires_in\":3600,\"refresh_token\":\"refresh-token\",\"scope\":\"astra:db:read\"}"
            );

            val config = AstraConfig.readAstraConfigFile(ctx.get(), null, false);
            assertThat(config.lookupLoginGrant(ProfileName.mkUnsafe("bare-grant-profile"))).hasValueSatisfying(grant -> {
                assertThat(grant.requestedScope()).isEmpty();
                assertThat(grant.requestedResources()).isEmpty();
                assertThat(grant.scope()).hasValue("astra:db:read");
                assertThat(grant.aud()).isEmpty();
            });
        }

        @Test
        void the_default_copy_carries_the_grant_too() {
            val jwt = jwtWithClaims("{\"aud\":\"https://other.example/api\",\"scp\":\"astra:db:read\"}");

            loginReturning(
                url -> new LoginRequest(Optional.of(url), Optional.of(ProfileName.mkUnsafe("grant-default")), true, Optional.empty(), List.of(), Optional.empty(), Optional.empty()),
                "{\"access_token\":\"" + jwt + "\",\"token_type\":\"Bearer\",\"expires_in\":3600,\"refresh_token\":\"refresh-token\"}"
            );

            val config = AstraConfig.readAstraConfigFile(ctx.get(), null, false);
            assertThat(config.lookupLoginGrant(ProfileName.DEFAULT)).isEqualTo(config.lookupLoginGrant(ProfileName.mkUnsafe("grant-default"))).isPresent();
        }

        @Test
        void the_tokens_are_stored_apart_from_the_grant_keys() {
            val jwt = jwtWithClaims("{\"scp\":\"astra:db:read\"}");

            loginReturning(
                url -> new LoginRequest(Optional.of(url), Optional.of(ProfileName.mkUnsafe("split-profile")), false, Optional.empty(), List.of(), Optional.empty(), Optional.empty()),
                "{\"access_token\":\"" + jwt + "\",\"token_type\":\"Bearer\",\"expires_in\":3600,\"refresh_token\":\"refresh-1\"}"
            );

            val section = AstraConfig.readAstraConfigFile(ctx.get(), null, false).lookupSection("split-profile").orElseThrow();
            val tokenKeys = java.util.List.of(AstraConfig.SESSION_TOKEN_KEY, AstraConfig.REFRESH_TOKEN_KEY, AstraConfig.TOKEN_EXPIRES_AT_KEY);
            assertThat(section.pairs()).filteredOn(p -> tokenKeys.contains(p.key())).hasSize(3);
            assertThat(section.pairs()).filteredOn(p -> p.key().startsWith("ASTRA_GRANT_")).isNotEmpty()
                .allSatisfy(p -> assertThat(p.value()).doesNotContain(jwt).doesNotContain("refresh-1"));
        }
    }

    // -----------------------------------------------------------------------------------------
    // Test – the login that a new login replaces is revoked at the server
    // -----------------------------------------------------------------------------------------

    @Nested
    class replaced_login {
        private static final String JWT_1 = "eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJ1c2VyMSJ9.sig1";
        private static final String JWT_2 = "eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJ1c2VyMiJ9.sig2";

        /** One entry per revoke call that reached a mock server: {@code <server port>:<token>}. */
        private final List<String> revokeCalls = new CopyOnWriteArrayList<>();
        /** The session token the profile held in the config file at the moment the revoke call arrived. */
        private final java.util.concurrent.atomic.AtomicReference<Optional<String>> tokenSavedAtRevoke = new java.util.concurrent.atomic.AtomicReference<>();
        private final java.util.concurrent.atomic.AtomicInteger revokeStatus = new java.util.concurrent.atomic.AtomicInteger(200);
        private final List<HttpServer> servers = new ArrayList<>();
        private int logins = 0;

        @AfterEach
        void stopServers() {
            servers.forEach(s -> s.stop(0));
        }

        private int portOf(HttpServer server) {
            return server.getAddress().getPort();
        }

        /** Runs a full login against a new mock server (kept running, so a later login can revoke at it) that answers the token exchange with {@code jwt} and {@code refreshToken}. */
        @SneakyThrows
        private HttpServer loginAs(String profileName, boolean setAsDefault, String jwt, String refreshToken) {
            val server = newMockAuthServer();
            servers.add(server);
            server.createContext("/v2/oauth/token", exchange -> respond(exchange, 200, "application/json",
                "{\"access_token\":\"" + jwt + "\",\"token_type\":\"Bearer\",\"expires_in\":3600,\"refresh_token\":\"" + refreshToken + "\"}"));
            server.createContext("/v2/oauth/revoke", exchange -> {
                revokeCalls.add(portOf(server) + ":" + HttpUtils.formDecode(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)).get("token"));
                tokenSavedAtRevoke.set(sessionTokenOf(profileName));
                respond(exchange, revokeStatus.get(), "application/json", "{}");
            });
            server.start();

            val future = startOperation(new LoginRequest(
                Optional.of("http://127.0.0.1:" + portOf(server) + "/v1/login"),
                Optional.of(ProfileName.mkUnsafe(profileName)),
                setAsDefault, Optional.empty(), List.of(), Optional.empty(), Optional.empty()
            ));

            val authorizeUrl = waitForAuthorizeUrl(logins++);
            assertThat(authorizeUrl).isNotNull();
            sendCallback(portFrom(authorizeUrl), "fake-code", queryParam(authorizeUrl, "state"));

            assertThat(future.get(10, TimeUnit.SECONDS)).isInstanceOf(LoginOperation.LoginSuccess.class);
            return server;
        }

        private Optional<String> sessionTokenOf(String section) {
            return AstraConfig.readAstraConfigFile(ctx.get(), null, false).lookupSection(section).flatMap(s -> s.lookupKey(AstraConfig.SESSION_TOKEN_KEY));
        }

        @Test
        void the_old_refresh_token_is_revoked_once_and_only_after_the_new_login_is_saved() {
            val first = loginAs("work", false, JWT_1, "refresh-1");
            assertThat(revokeCalls).isEmpty();

            loginAs("work", false, JWT_2, "refresh-2");

            assertThat(revokeCalls).containsExactly(portOf(first) + ":refresh-1");
            assertThat(tokenSavedAtRevoke.get()).hasValue(JWT_2);
            assertThat(sessionTokenOf("work")).hasValue(JWT_2);
        }

        @Test
        void a_first_login_revokes_nothing() {
            loginAs("work", true, JWT_1, "refresh-1");

            assertThat(revokeCalls).isEmpty();
        }

        @Test
        void the_old_login_is_revoked_at_its_own_stored_endpoint_not_at_the_new_servers() {
            val first = loginAs("work", false, JWT_1, "refresh-1");

            val second = loginAs("work", false, JWT_2, "refresh-2");

            assertThat(portOf(second)).isNotEqualTo(portOf(first));
            assertThat(revokeCalls).containsExactly(portOf(first) + ":refresh-1");
        }

        @Test
        void a_default_copy_of_the_old_login_does_not_cause_a_second_revoke() {
            val first = loginAs("work", true, JWT_1, "refresh-1");
            assertThat(sessionTokenOf("default")).hasValue(JWT_1);

            loginAs("work", false, JWT_2, "refresh-2");

            assertThat(revokeCalls).containsExactly(portOf(first) + ":refresh-1");
            assertThat(sessionTokenOf("default")).hasValue(JWT_2);
        }

        @Test
        void logging_in_as_default_revokes_the_login_that_another_profile_shares() {
            val first = loginAs("work", true, JWT_1, "refresh-1");

            loginAs("default", false, JWT_2, "refresh-2");

            assertThat(revokeCalls).containsExactly(portOf(first) + ":refresh-1");
            assertThat(sessionTokenOf("work")).hasValue(JWT_2);
            assertThat(sessionTokenOf("default")).hasValue(JWT_2);
        }

        @Test
        void a_login_in_another_profile_is_not_revoked() {
            loginAs("work", false, JWT_1, "refresh-1");

            loginAs("other", false, JWT_2, "refresh-2");

            assertThat(revokeCalls).isEmpty();
            assertThat(sessionTokenOf("work")).hasValue(JWT_1);
        }

        @Test
        void a_failed_revoke_still_leaves_the_new_login_saved_and_prints_nothing() {
            loginAs("work", true, JWT_1, "refresh-1");
            revokeStatus.set(400);

            loginAs("work", true, JWT_2, "refresh-2");

            assertThat(revokeCalls).hasSize(1);
            assertThat(sessionTokenOf("work")).hasValue(JWT_2);
            assertThat(sessionTokenOf("default")).hasValue(JWT_2);
            assertThat(ctx.rawOutput().stream().map(TestCliContext.OutputLine::unwrap)).noneMatch(l -> l.toLowerCase().contains("revo"));
        }

        @Test
        void a_login_saved_without_a_stored_revocation_endpoint_is_replaced_without_a_revoke() {
            val config = AstraConfig.readAstraConfigFile(ctx.get(), null, true);
            config.modify(modCtx -> modCtx.createWebProfile(ProfileName.mkUnsafe("work"), SessionToken.mkUnsafe(JWT_1), RefreshToken.mkUnsafe("refresh-1"), Instant.now().plusSeconds(3600), AstraEnvironment.PROD));

            loginAs("work", false, JWT_2, "refresh-2");

            assertThat(revokeCalls).isEmpty();
            assertThat(sessionTokenOf("work")).hasValue(JWT_2);
        }

        @Test
        @SneakyThrows
        void a_profile_holding_an_astracs_token_is_refused_and_nothing_is_revoked() {
            AstraConfig.readAstraConfigFile(ctx.get(), null, true).modify(modCtx ->
                modCtx.createProfile(ProfileName.mkUnsafe("work"), Fixtures.Token, AstraEnvironment.PROD)
            );
            val server = newMockAuthServer();
            servers.add(server);
            server.createContext("/v2/oauth/revoke", exchange -> {
                revokeCalls.add("called");
                respond(exchange, 200, "application/json", "{}");
            });
            server.start();

            val result = startOperation(new LoginRequest(
                Optional.of("http://127.0.0.1:" + portOf(server) + "/v1/login"),
                Optional.of(ProfileName.mkUnsafe("work")),
                false, Optional.empty(), List.of(), Optional.empty(), Optional.empty()
            )).get(10, TimeUnit.SECONDS);

            assertThat(result).isInstanceOf(LoginOperation.LoginError.class);
            assertThat(revokeCalls).isEmpty();
            assertThat(AstraConfig.readAstraConfigFile(ctx.get(), null, false).lookupProfile(ProfileName.mkUnsafe("work")).orElseThrow().token()).isEqualTo(Fixtures.Token);
        }
    }

}
