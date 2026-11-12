package com.dtsx.astra.cli.unit.commands;

import com.dtsx.astra.cli.core.config.AstraConfig;
import com.dtsx.astra.cli.core.config.ProfileName;
import com.dtsx.astra.cli.core.credentials.CredentialStorageFactory;
import com.dtsx.astra.cli.core.credentials.FileFallbackStorage;
import com.dtsx.astra.cli.core.models.AstraToken;
import com.dtsx.astra.cli.operations.LoginOperation;
import com.dtsx.astra.cli.operations.LoginOperation.LoginRequest;
import com.dtsx.astra.cli.operations.LoginOperation.LoginResult;
import com.dtsx.astra.cli.testlib.Fixtures;
import com.dtsx.astra.cli.testlib.doubles.InMemoryCredentialStorage;
import com.dtsx.astra.cli.testlib.extensions.context.TestCliContext;
import com.dtsx.astra.cli.testlib.extensions.context.UseTestCtx;
import com.dtsx.astra.sdk.utils.AstraEnvironment;
import com.sun.net.httpserver.HttpServer;
import lombok.SneakyThrows;
import lombok.val;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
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
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.*;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for the RFC 7636 PKCE login flow in LoginOperation.
 *
 * Each test starts the operation on a background thread, drives the loopback callback itself
 * (simulating what the browser would do after the AS redirects), and asserts the result.
 */
public class LoginCmdTest {

    @UseTestCtx(fs = "jimfs")
    private TestCliContext ctx;

    // Tests run on a TTY, so the storage prompt is skipped by the file-backed storage unless a test installs a keychain double.
    @BeforeEach
    void useFileStorage() {
        CredentialStorageFactory.setOverrideForTest(new FileFallbackStorage());
    }

    @AfterEach
    void clearKeychain() {
        CredentialStorageFactory.clearOverrideForTest();
    }

    // -----------------------------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------------------------

    private static final Pattern PORT_RE = Pattern.compile("localhost:(\\d+)/callback");

    /**
     * Starts a {@link LoginOperation} on a background thread and returns its Future.
     * The test drives the callback and mock token endpoint itself.
     */
    private Future<LoginResult> startOperation(LoginRequest request) {
        val exec = Executors.newSingleThreadExecutor();
        return exec.submit(() -> new LoginOperation(ctx.get(), request).execute());
    }

    /**
     * Polls stdout until a line containing "localhost:" appears, then returns that line
     * (URL-decoded so encoded redirect_uri params are readable).
     */
    @SneakyThrows
    private String waitForAuthorizeUrl() {
        for (int i = 0; i < 200; i++) {
            Thread.sleep(30);
            val line = ctx.rawOutput().stream()
                .map(TestCliContext.OutputLine::unwrap)
                .map(s -> URLDecoder.decode(s, StandardCharsets.UTF_8))
                .filter(s -> s.contains("localhost:"))
                .findFirst().orElse(null);
            if (line != null) return line;
        }
        return null;
    }

    /** Parse {@code localhost:PORT/callback} from the printed authorize URL line. */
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

    /** Send a GET to the loopback callback simulating a browser redirect from the AS. */
    @SneakyThrows
    private static int sendCallback(int port, String code, String state) {
        val raw = "http://localhost:" + port + "/callback"
            + "?code=" + URLEncoder.encode(code, StandardCharsets.UTF_8)
            + "&state=" + URLEncoder.encode(state, StandardCharsets.UTF_8);
        val conn = (HttpURLConnection) new URL(raw).openConnection();
        conn.setRequestMethod("GET");
        conn.setConnectTimeout(5_000);
        conn.setReadTimeout(5_000);
        int rc = conn.getResponseCode();
        conn.disconnect();
        return rc;
    }

    /** Send a callback with an error response (AS rejected the request). */
    @SneakyThrows
    private static int sendErrorCallback(int port, String error, String description) {
        val raw = "http://localhost:" + port + "/callback"
            + "?error=" + URLEncoder.encode(error, StandardCharsets.UTF_8)
            + "&error_description=" + URLEncoder.encode(description, StandardCharsets.UTF_8);
        val conn = (HttpURLConnection) new URL(raw).openConnection();
        conn.setRequestMethod("GET");
        conn.setConnectTimeout(5_000);
        conn.setReadTimeout(5_000);
        int rc = conn.getResponseCode();
        conn.disconnect();
        return rc;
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
            val expectedResource = dbEndpoint + "/v1/mcp";

            // Spin up a mock POST /v2/oauth/token endpoint
            val mockTokenServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            val tokenEndpointCalled = new CountDownLatch(1);
            val receivedVerifier = new java.util.concurrent.atomic.AtomicReference<String>();
            val mockPortHolder = new java.util.concurrent.atomic.AtomicInteger();

            mockTokenServer.createContext("/v2/oauth/token", exchange -> {
                val bodyBytes = exchange.getRequestBody().readAllBytes();
                val body = new String(bodyBytes, StandardCharsets.UTF_8);
                val params = parseForm(body);

                assertThat(params).containsEntry("grant_type", "authorization_code");
                assertThat(params).containsEntry("code", fakeCode);
                assertThat(params).containsEntry("client_id", "astra-cli");
                assertThat(params).containsKey("code_verifier");
                assertThat(params).containsKey("redirect_uri");

                assertThat(params).containsEntry("resource", expectedResource);

                receivedVerifier.set(params.get("code_verifier"));

                val resp = ("{\"access_token\":\"" + fakeJwt + "\",\"token_type\":\"Bearer\",\"expires_in\":3600}").getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, resp.length);
                try (val os = exchange.getResponseBody()) { os.write(resp); }
                tokenEndpointCalled.countDown();
            });
            mockTokenServer.start();
            int mockPort = mockTokenServer.getAddress().getPort();
            mockPortHolder.set(mockPort);

            try {
                // Use http://localhost:<mockPort>/v1/login so sessionBase = http://localhost:<mockPort>
                val loginBaseUrl = "http://localhost:" + mockPort + "/v1/login";
                val request = new LoginRequest(
                    Optional.of(loginBaseUrl),
                    Optional.of(ProfileName.mkUnsafe("pkce-profile")),
                    true,
                    Optional.empty(),
                    Optional.of(dbEndpoint),
                    Optional.empty()
                );
                val future = startOperation(request);

                val authorizeUrl = waitForAuthorizeUrl();
                assertThat(authorizeUrl).as("authorize URL must be printed").isNotNull();

                // Verify PKCE params are present
                assertThat(queryParam(authorizeUrl, "response_type")).isEqualTo("code");
                assertThat(queryParam(authorizeUrl, "client_id")).isEqualTo("astra-cli");
                assertThat(queryParam(authorizeUrl, "code_challenge_method")).isEqualTo("S256");
                assertThat(queryParam(authorizeUrl, "resource")).isEqualTo(expectedResource);

                val printedChallenge = queryParam(authorizeUrl, "code_challenge");
                val state = queryParam(authorizeUrl, "state");
                val callbackPort = portFrom(authorizeUrl);

                // Send the browser callback with code + matching state
                val httpStatus = sendCallback(callbackPort, fakeCode, state);
                assertThat(httpStatus).isEqualTo(200);

                val result = future.get(10, TimeUnit.SECONDS);
                assertThat(result).isInstanceOf(LoginOperation.LoginSuccess.class);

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
    // Test – RFC 8707 resource indicator
    // -----------------------------------------------------------------------------------------

    @Nested
    class resource_indicator {

        private static final String FAKE_JWT = "eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJ1c2VyMSJ9.sig";

        /** Runs a full login against a mock token endpoint; returns the token request's form params. */
        @SneakyThrows
        private Map<String, String> loginAndCaptureTokenRequest(LoginRequestFactory requestFactory, java.util.function.Consumer<String> authorizeUrlCheck) {
            val tokenParams = new java.util.concurrent.atomic.AtomicReference<Map<String, String>>();
            val mockServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            mockServer.createContext("/v2/oauth/token", exchange -> {
                tokenParams.set(parseForm(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
                val resp = ("{\"access_token\":\"" + FAKE_JWT + "\",\"token_type\":\"Bearer\",\"expires_in\":3600}").getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, resp.length);
                try (val os = exchange.getResponseBody()) { os.write(resp); }
            });
            mockServer.start();

            try {
                val future = startOperation(requestFactory.make("http://localhost:" + mockServer.getAddress().getPort() + "/v1/login"));
                val authorizeUrl = waitForAuthorizeUrl();
                assertThat(authorizeUrl).isNotNull();
                authorizeUrlCheck.accept(authorizeUrl);

                sendCallback(portFrom(authorizeUrl), "fake-code", queryParam(authorizeUrl, "state"));
                assertThat(future.get(10, TimeUnit.SECONDS)).isInstanceOf(LoginOperation.LoginSuccess.class);
            } finally {
                mockServer.stop(0);
            }
            return tokenParams.get();
        }

        private interface LoginRequestFactory {
            LoginRequest make(String loginUrl);
        }

        @Test
        void no_resource_is_sent_without_a_target_database() {
            val params = loginAndCaptureTokenRequest(
                url -> new LoginRequest(Optional.of(url), Optional.of(ProfileName.mkUnsafe("nores-profile")), false),
                authorizeUrl -> assertThat(authorizeUrl).doesNotContain("resource=")
            );

            assertThat(params).doesNotContainKey("resource");
        }

        @Test
        void explicit_resource_wins_over_database() {
            val params = loginAndCaptureTokenRequest(
                url -> new LoginRequest(
                    Optional.of(url), Optional.of(ProfileName.mkUnsafe("explicit-profile")), false,
                    Optional.of("https://explicit.example/v1/mcp"),
                    Optional.of("https://1e609420-3120-499d-bc90-60af90190ef5-us-east-2.apps.astra.datastax.com"),
                    Optional.empty()
                ),
                authorizeUrl -> assertThat(queryParam(authorizeUrl, "resource")).isEqualTo("https://explicit.example/v1/mcp")
            );

            assertThat(params).containsEntry("resource", "https://explicit.example/v1/mcp");
        }

        @Test
        @SneakyThrows
        void invalid_database_endpoint_fails_before_opening_the_browser() {
            val future = startOperation(new LoginRequest(
                Optional.of("http://localhost:1/v1/login"), Optional.of(ProfileName.mkUnsafe("baddb-profile")), false,
                Optional.empty(),
                Optional.of("https://example.com"),
                Optional.empty()
            ));

            assertThat(future.get(10, TimeUnit.SECONDS))
                .asInstanceOf(InstanceOfAssertFactories.type(LoginOperation.LoginError.class))
                .satisfies(e -> assertThat(e.message()).contains("Not a valid Astra database endpoint"));
            assertThat(ctx.rawOutput().stream().map(TestCliContext.OutputLine::unwrap)).noneMatch(l -> l.contains("authorize"));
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
            val mockTokenServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            mockTokenServer.createContext("/v2/oauth/token", exchange -> {
                // should never be reached
                exchange.sendResponseHeaders(500, 0);
                exchange.getResponseBody().close();
            });
            mockTokenServer.start();
            int mockPort = mockTokenServer.getAddress().getPort();

            try {
                val loginBaseUrl = "http://localhost:" + mockPort + "/v1/login";
                val future = startOperation(new LoginRequest(
                    Optional.of(loginBaseUrl),
                    Optional.of(ProfileName.mkUnsafe("state-profile")),
                    false
                ));

                val authorizeUrl = waitForAuthorizeUrl();
                assertThat(authorizeUrl).isNotNull();
                val callbackPort = portFrom(authorizeUrl);

                // Send a callback with a different state value
                sendCallback(callbackPort, "somecode", "WRONG-STATE-VALUE");

                val result = future.get(10, TimeUnit.SECONDS);
                assertThat(result)
                    .asInstanceOf(InstanceOfAssertFactories.type(LoginOperation.LoginError.class))
                    .satisfies(e -> assertThat(e.message()).containsIgnoringCase("state"));
            } finally {
                mockTokenServer.stop(0);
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
            val mockTokenServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            mockTokenServer.createContext("/v2/oauth/token", exchange -> {
                exchange.sendResponseHeaders(500, 0);
                exchange.getResponseBody().close();
            });
            mockTokenServer.start();
            int mockPort = mockTokenServer.getAddress().getPort();

            try {
                val loginBaseUrl = "http://localhost:" + mockPort + "/v1/login";
                val future = startOperation(new LoginRequest(
                    Optional.of(loginBaseUrl),
                    Optional.of(ProfileName.mkUnsafe("err-profile")),
                    false
                ));

                val authorizeUrl = waitForAuthorizeUrl();
                assertThat(authorizeUrl).isNotNull();
                val callbackPort = portFrom(authorizeUrl);

                sendErrorCallback(callbackPort, "access_denied", "The user denied the request.");

                val result = future.get(10, TimeUnit.SECONDS);
                assertThat(result)
                    .asInstanceOf(InstanceOfAssertFactories.type(LoginOperation.LoginError.class))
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
    // Test – token endpoint returns error
    // -----------------------------------------------------------------------------------------

    @Nested
    class token_endpoint_error {

        @Test
        @SneakyThrows
        void returns_login_error_when_token_exchange_fails() {
            val mockTokenServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            mockTokenServer.createContext("/v2/oauth/token", exchange -> {
                val resp = "{\"error\":\"invalid_grant\",\"error_description\":\"Code not found.\"}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(400, resp.length);
                try (val os = exchange.getResponseBody()) { os.write(resp); }
            });
            mockTokenServer.start();
            int mockPort = mockTokenServer.getAddress().getPort();

            try {
                val loginBaseUrl = "http://localhost:" + mockPort + "/v1/login";
                val future = startOperation(new LoginRequest(
                    Optional.of(loginBaseUrl),
                    Optional.of(ProfileName.mkUnsafe("tokenerr-profile")),
                    false
                ));

                val authorizeUrl = waitForAuthorizeUrl();
                assertThat(authorizeUrl).isNotNull();
                val state = queryParam(authorizeUrl, "state");
                val callbackPort = portFrom(authorizeUrl);

                sendCallback(callbackPort, "fake-code", state);

                val result = future.get(10, TimeUnit.SECONDS);
                assertThat(result)
                    .asInstanceOf(InstanceOfAssertFactories.type(LoginOperation.LoginError.class))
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
            // We can't wait 120 s; instead simulate a callback with no useful params so the
            // operation unblocks and fails gracefully.
            val mockTokenServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            mockTokenServer.createContext("/v2/oauth/token", exchange -> {
                exchange.sendResponseHeaders(500, 0);
                exchange.getResponseBody().close();
            });
            mockTokenServer.start();
            int mockPort = mockTokenServer.getAddress().getPort();

            try {
                val future = startOperation(new LoginRequest(
                    Optional.of("http://localhost:" + mockPort + "/v1/login"),
                    Optional.of(ProfileName.mkUnsafe("timeout-profile")),
                    false
                ));

                val authorizeUrl = waitForAuthorizeUrl();
                assertThat(authorizeUrl).isNotNull();
                val callbackPort = portFrom(authorizeUrl);

                // Send callback with no code and a wrong state → latch released, then error path
                sendCallback(callbackPort, "", "WRONG-STATE");

                val result = future.get(10, TimeUnit.SECONDS);
                assertThat(result).isInstanceOf(LoginOperation.LoginError.class);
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

            val mockTokenServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            mockTokenServer.createContext("/v2/oauth/token", exchange -> {
                val resp = ("{\"access_token\":\"" + fakeJwt + "\",\"token_type\":\"Bearer\",\"expires_in\":3600}").getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, resp.length);
                try (val os = exchange.getResponseBody()) { os.write(resp); }
            });
            mockTokenServer.start();
            int mockPort = mockTokenServer.getAddress().getPort();

            try {
                val future = startOperation(new LoginRequest(
                    Optional.of("http://localhost:" + mockPort + "/v1/login"),
                    Optional.of(ProfileName.mkUnsafe("named-profile")),
                    false
                ));

                val authorizeUrl = waitForAuthorizeUrl();
                assertThat(authorizeUrl).isNotNull();
                val state = queryParam(authorizeUrl, "state");
                val callbackPort = portFrom(authorizeUrl);

                sendCallback(callbackPort, fakeCode, state);

                val result = future.get(10, TimeUnit.SECONDS);
                assertThat(result)
                    .asInstanceOf(InstanceOfAssertFactories.type(LoginOperation.LoginSuccess.class))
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
        private LoginResult loginReturning(String profileName, String jwt, Optional<Boolean> useKeychain) {
            val mockServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            mockServer.createContext("/v2/oauth/token", exchange -> {
                val resp = ("{\"access_token\":\"" + jwt + "\",\"token_type\":\"Bearer\",\"expires_in\":3600}").getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, resp.length);
                try (val os = exchange.getResponseBody()) { os.write(resp); }
            });
            mockServer.start();

            try {
                val future = startOperation(new LoginRequest(
                    Optional.of("http://localhost:" + mockServer.getAddress().getPort() + "/v1/login"),
                    Optional.of(ProfileName.mkUnsafe(profileName)),
                    false,
                    Optional.empty(),
                    Optional.empty(),
                    useKeychain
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
                Optional.of("http://localhost:1/v1/login"),
                Optional.of(ProfileName.mkUnsafe("work")),
                false
            )).get(10, TimeUnit.SECONDS);

            assertThat(result)
                .asInstanceOf(InstanceOfAssertFactories.type(LoginOperation.LoginError.class))
                .satisfies(e -> assertThat(e.message()).contains("--name"));

            val saved = AstraConfig.readAstraConfigFile(ctx.get(), null, false).lookupProfile(ProfileName.mkUnsafe("work")).orElseThrow();
            assertThat(saved.isSessionToken()).isFalse();
            assertThat(saved.token()).isEqualTo(Fixtures.Token);
        }

        @Test
        @SneakyThrows
        void writes_only_the_session_key_when_the_keychain_is_declined() {
            assertThat(loginReturning("plain", JWT, Optional.of(false))).isInstanceOf(LoginOperation.LoginSuccess.class);

            val section = AstraConfig.readAstraConfigFile(ctx.get(), null, false).lookupSection("plain").orElseThrow();
            assertThat(section.lookupKey(AstraConfig.SESSION_TOKEN_KEY)).hasValue(JWT);
            assertThat(section.lookupKey(AstraConfig.TOKEN_KEY)).isEmpty();
            assertThat(section.lookupKey(AstraConfig.SESSION_STORAGE_KEY)).isEmpty();
        }

        @Test
        @SneakyThrows
        void stores_the_session_jwt_in_the_keychain_when_enabled() {
            val keychain = new InMemoryCredentialStorage();
            CredentialStorageFactory.setOverrideForTest(keychain);

            assertThat(loginReturning("vault", JWT, Optional.of(true))).isInstanceOf(LoginOperation.LoginSuccess.class);

            val section = AstraConfig.readAstraConfigFile(ctx.get(), null, false).lookupSection("vault").orElseThrow();
            assertThat(section.lookupKey(AstraConfig.SESSION_STORAGE_KEY)).hasValue("keychain");
            assertThat(section.lookupKey(AstraConfig.SESSION_TOKEN_KEY)).isEmpty();
            assertThat(keychain.retrieve(CredentialStorageFactory.SERVICE_NAME, "vault.ASTRA_SESSION_TOKEN")).isEqualTo(JWT);

            val saved = AstraConfig.readAstraConfigFile(ctx.get(), null, false).lookupProfile(ProfileName.mkUnsafe("vault")).orElseThrow();
            assertThat(saved.isSessionToken()).isTrue();
            assertThat(saved.token().unsafeUnwrap()).isEqualTo(JWT);
        }

        @Test
        @SneakyThrows
        void refreshes_an_existing_session_profile_in_place() {
            AstraConfig.readAstraConfigFile(ctx.get(), null, true).modify(modCtx ->
                modCtx.createSessionProfile(ProfileName.mkUnsafe("work"), AstraToken.mkUnsafe(JWT), false)
            );

            assertThat(loginReturning("work", NEW_JWT, Optional.of(false))).isInstanceOf(LoginOperation.LoginSuccess.class);

            val saved = AstraConfig.readAstraConfigFile(ctx.get(), null, false).lookupProfile(ProfileName.mkUnsafe("work")).orElseThrow();
            assertThat(saved.isSessionToken()).isTrue();
            assertThat(saved.token().unsafeUnwrap()).isEqualTo(NEW_JWT);
        }
    }

    @Nested
    class single_bearer_jwt {

        private static final String FAKE_JWT = "eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJ0ZXN0In0.sig";

        @Test
        @SneakyThrows
        void stores_the_token_response_jwt_as_the_profile_token() {
            val mockServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);

            mockServer.createContext("/v2/oauth/token", exchange -> {
                val resp = ("{\"access_token\":\"" + FAKE_JWT + "\",\"token_type\":\"Bearer\",\"expires_in\":3600}").getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, resp.length);
                try (val os = exchange.getResponseBody()) { os.write(resp); }
            });
            mockServer.start();

            try {
                val future = startOperation(new LoginRequest(
                    Optional.of("http://localhost:" + mockServer.getAddress().getPort() + "/v1/login"),
                    Optional.of(ProfileName.mkUnsafe("jwt-profile")),
                    true
                ));

                val authorizeUrl = waitForAuthorizeUrl();
                assertThat(authorizeUrl).isNotNull();
                sendCallback(portFrom(authorizeUrl), "fake-code", queryParam(authorizeUrl, "state"));

                assertThat(future.get(10, TimeUnit.SECONDS)).isInstanceOf(LoginOperation.LoginSuccess.class);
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
    // Utility
    // -----------------------------------------------------------------------------------------

    /** Parse an {@code application/x-www-form-urlencoded} body into a Map. */
    private static Map<String, String> parseForm(String body) {
        val result = new java.util.HashMap<String, String>();
        if (body == null || body.isBlank()) return result;
        for (val pair : body.split("&")) {
            val kv = pair.split("=", 2);
            if (kv.length == 2) {
                result.put(
                    URLDecoder.decode(kv[0], StandardCharsets.UTF_8),
                    URLDecoder.decode(kv[1], StandardCharsets.UTF_8)
                );
            }
        }
        return result;
    }
}
