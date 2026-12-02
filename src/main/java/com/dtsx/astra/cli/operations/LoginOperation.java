package com.dtsx.astra.cli.operations;

import com.dtsx.astra.cli.core.CliContext;
import com.dtsx.astra.cli.core.config.AstraConfig;
import com.dtsx.astra.cli.core.config.ProfileName;
import com.dtsx.astra.cli.core.credentials.CredentialStorageFactory;
import com.dtsx.astra.cli.core.credentials.FileFallbackStorage;
import com.dtsx.astra.cli.core.datatypes.NEList;
import com.dtsx.astra.cli.core.models.AstraToken;
import com.dtsx.astra.cli.operations.LoginOperation.LoginResult;
import com.dtsx.astra.cli.utils.McpResourceUrl;
import com.dtsx.astra.sdk.utils.AstraEnvironment;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import lombok.RequiredArgsConstructor;
import lombok.val;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Browser login using the OAuth 2.0 Authorization Code flow with PKCE (RFC 7636, S256) and a
 * loopback redirect (RFC 8252).
 *
 * <ol>
 *   <li>Read the authorization server metadata from {@code <session>/.well-known/oauth-authorization-server}.</li>
 *   <li>Generate a random {@code code_verifier}; derive {@code code_challenge = BASE64URL(SHA256(verifier))}.</li>
 *   <li>Open the discovered authorization endpoint in the browser with the challenge and a random {@code state}.</li>
 *   <li>Receive {@code ?code=&state=&iss=} on {@code http://127.0.0.1:<port>/callback}.</li>
 *   <li>Exchange the code + verifier at the discovered token endpoint (back channel) for a Bearer JWT, which becomes the profile token.</li>
 * </ol>
 */
@RequiredArgsConstructor
public class LoginOperation implements Operation<LoginResult> {
    private static final int TIMEOUT_SECONDS = 120;
    private static final String CALLBACK_PATH = "/callback";
    private static final String CLIENT_ID = "astra-cli";
    private static final String DISCOVERY_PATH = "/.well-known/oauth-authorization-server";
    private static final String DEFAULT_LOGIN_URL = "https://astra.datastax.com/v1/login";
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private static final String SUCCESS_HTML = """
        <!doctype html>
        <html><head><title>Astra CLI Login</title></head>
        <body style="font-family:sans-serif;text-align:center;padding-top:80px">
          <h2>✓ Login successful!</h2>
          <p>You can close this tab and return to the terminal.</p>
        </body></html>
        """;

    private static final String ERROR_HTML = """
        <!doctype html>
        <html><head><title>Astra CLI Login</title></head>
        <body style="font-family:sans-serif;text-align:center;padding-top:80px">
          <h2>✗ Login failed</h2>
          <p>The login response was invalid or was rejected. Return to the terminal for details.</p>
        </body></html>
        """;

    private final CliContext ctx;
    private final LoginRequest request;

    /**
     * {@code resource} overrides the one derived from the {@code database} endpoint; with neither, no resource is sent.
     * {@code useKeychain} empty means ask (or keep the keychain when not on a TTY).
     */
    public record LoginRequest(
        Optional<String> loginBaseUrl,
        Optional<ProfileName> profileName,
        boolean setAsDefault,
        Optional<String> resource,
        Optional<String> database,
        Optional<Boolean> useKeychain
    ) {
        public LoginRequest(Optional<String> loginBaseUrl, Optional<ProfileName> profileName, boolean setAsDefault) {
            this(loginBaseUrl, profileName, setAsDefault, Optional.empty(), Optional.empty(), Optional.empty());
        }

        public LoginRequest(Optional<String> loginBaseUrl, Optional<ProfileName> profileName, boolean setAsDefault, Optional<String> resource, Optional<String> database) {
            this(loginBaseUrl, profileName, setAsDefault, resource, database, Optional.empty());
        }
    }

    public record StorageChoice(String label, boolean useKeychain) {}

    public sealed interface LoginResult {}
    public record LoginSuccess(ProfileName profileName, boolean isDefault) implements LoginResult {}
    public record LoginCancelled() implements LoginResult {}
    public record LoginError(String message) implements LoginResult {}

    /** What the loopback server captured from the browser redirect. */
    private record CallbackParams(Optional<String> code, Optional<String> state, Optional<String> error, Optional<String> errorDescription, Optional<String> iss) {}

    @Override
    public LoginResult execute() {
        // RFC 8707: bind the token to the MCP server it is meant for via the resource parameter,
        // sent on both the authorization and the token request.
        final Optional<String> resource;
        try {
            resource = request.resource().or(() -> request.database().map(McpResourceUrl::fromDatabaseEndpoint));
        } catch (IllegalArgumentException e) {
            return new LoginError(e.getMessage());
        }

        val profileName = request.profileName().orElse(ProfileName.mkUnsafe("default"));
        val existing = AstraConfig.readAstraConfigFile(ctx, null, true).lookupProfile(profileName);
        if (existing.isPresent() && !existing.get().isSessionToken()) {
            return new LoginError("Profile '" + profileName.unwrap() + "' holds an AstraCS token (ASTRA_DB_APPLICATION_TOKEN), which login does not overwrite. "
                + "Use --name <other-profile> to log in under a different profile name.");
        }

        val sessionBase = sessionBase();
        final Discovery discovery;
        try {
            discovery = fetchDiscovery(sessionBase);
        } catch (IOException | IllegalArgumentException e) {
            return new LoginError("Could not load the login server metadata from " + sessionBase + ": " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new LoginCancelled();
        }

        int port;
        try {
            port = findFreePort();
        } catch (IOException e) {
            return new LoginError("Could not find a free local port: " + e.getMessage());
        }

        val codeVerifier = generateCodeVerifier();
        val codeChallenge = computeCodeChallenge(codeVerifier);
        val expectedState = randomUrlSafe(32);
        val redirectUri = "http://127.0.0.1:" + port + CALLBACK_PATH;

        val callbackHolder = new AtomicReference<CallbackParams>();
        val latch = new CountDownLatch(1);

        HttpServer server;
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        } catch (IOException e) {
            return new LoginError("Could not start local callback server: " + e.getMessage());
        }

        server.createContext(CALLBACK_PATH, exchange -> {
            val params = parseQueryParams(Optional.ofNullable(exchange.getRequestURI().getRawQuery()).orElse(""));
            val callback = new CallbackParams(
                nonBlank(params.get("code")),
                nonBlank(params.get("state")),
                nonBlank(params.get("error")),
                nonBlank(params.get("error_description")),
                nonBlank(params.get("iss"))
            );

            val ok = callback.error().isEmpty()
                && callback.code().isPresent()
                && callback.state().map(s -> constantTimeEquals(s, expectedState)).orElse(false);

            val bytes = (ok ? SUCCESS_HTML : ERROR_HTML).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            exchange.sendResponseHeaders(200, bytes.length);
            try (val os = exchange.getResponseBody()) {
                os.write(bytes);
            }

            // Only the first callback counts; a stray request must not overwrite a valid one.
            if (callbackHolder.compareAndSet(null, callback)) {
                latch.countDown();
            }
        });

        server.setExecutor(Executors.newSingleThreadExecutor(r -> {
            val t = new Thread(r, "astra-cli-login-callback");
            t.setDaemon(true);
            return t;
        }));
        server.start();

        try {
            val authorizeUrl = discovery.authorizationEndpoint()
                + "?response_type=code"
                + "&client_id=" + enc(CLIENT_ID)
                + "&redirect_uri=" + enc(redirectUri)
                + "&state=" + enc(expectedState)
                + "&code_challenge=" + enc(codeChallenge)
                + "&code_challenge_method=S256"
                + resource.map(r -> "&resource=" + enc(r)).orElse("");

            val probeError = probeAuthorize(authorizeUrl);
            if (probeError.isPresent()) {
                return new LoginError(probeError.get());
            }

            if (resource.isEmpty()) {
                ctx.console().println("Warning: no --database was given, so this token is not bound to an MCP endpoint and MCP servers will reject it.");
                ctx.console().println("Run login again with --database <endpoint> to use it with MCP.");
                ctx.console().println();
            }

            ctx.console().println("Opening browser to complete login...");
            ctx.console().println("If a browser window does not open, visit:");
            ctx.console().println("  " + authorizeUrl);
            ctx.console().println();

            ctx.env().openUrl(authorizeUrl);

            if (!latch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                return new LoginCancelled();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new LoginCancelled();
        } finally {
            server.stop(1);
        }

        val callback = callbackHolder.get();

        // RFC 9207: check the issuer before trusting anything else in the response, including error parameters.
        if (callback.iss().isEmpty() || !callback.iss().get().equals(discovery.issuer())) {
            return new LoginError("Login response issuer did not match the authorization server (expected iss=" + discovery.issuer() + "); aborting.");
        }

        if (callback.error().isPresent()) {
            if (callback.error().get().equals("access_denied")) {
                return new LoginError("Login was cancelled or the login request was denied (access_denied)"
                    + callback.errorDescription().map(d -> ": " + d).orElse("") + ". No profile was saved.");
            }
            return new LoginError("Login was rejected: " + callback.error().get()
                + callback.errorDescription().map(d -> " (" + d + ")").orElse(""));
        }
        if (callback.state().isEmpty() || !constantTimeEquals(callback.state().get(), expectedState)) {
            return new LoginError("Login callback state did not match; aborting to prevent a forged callback.");
        }
        if (callback.code().isEmpty()) {
            return new LoginError("No authorization code was received in the callback.");
        }

        val exchange = doExchange(discovery.tokenEndpoint(), callback.code().get(), codeVerifier, redirectUri, resource);
        if (exchange.error() != null) {
            return new LoginError(exchange.error());
        }
        val token = AstraToken.mkUnsafe(exchange.accessToken());
        val useKeychain = promptStorageChoice();

        val env = resource.map(McpResourceUrl::environmentOf).orElse(AstraEnvironment.PROD);
        val config = AstraConfig.readAstraConfigFile(ctx, null, true);
        val expiresAt = exchange.expiresIn() != null ? Instant.now().plusSeconds(exchange.expiresIn()) : null;

        try {
            config.modify(modCtx -> {
                modCtx.deleteProfile(profileName);
                modCtx.createSessionProfile(profileName, token, exchange.refreshToken(), expiresAt, useKeychain, env);
                if (request.setAsDefault()) {
                    modCtx.setDefault(profileName);
                }
            });
        } catch (Exception e) {
            val tokenToRevoke = exchange.refreshToken() != null ? exchange.refreshToken() : exchange.accessToken();
            if (tokenToRevoke != null) {
                try {
                    new com.dtsx.astra.cli.utils.WebLoginClient(sessionBase).revoke(tokenToRevoke, CLIENT_ID);
                } catch (Exception revokeEx) {
                    ctx.log().debug("Failed to revoke token after local profile save failure: ", revokeEx.getMessage());
                }
            }
            throw e;
        }

        return new LoginSuccess(profileName, request.setAsDefault());
    }

    // -----------------------------------------------------------------------------------------
    // PKCE primitives (RFC 7636)
    // -----------------------------------------------------------------------------------------

    /** 32 random bytes → 43 base64url chars, within the RFC 7636 §4.1 range of 43–128. */
    static String generateCodeVerifier() {
        return randomUrlSafe(32);
    }

    /** {@code BASE64URL-ENCODE(SHA256(ASCII(code_verifier)))}, no padding (RFC 7636 §4.2). */
    static String computeCodeChallenge(String codeVerifier) {
        try {
            val digest = MessageDigest.getInstance("SHA-256").digest(codeVerifier.getBytes(StandardCharsets.US_ASCII));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required by every Java platform", e);
        }
    }

    private static String randomUrlSafe(int byteCount) {
        val bytes = new byte[byteCount];
        SECURE_RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static boolean constantTimeEquals(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    // -----------------------------------------------------------------------------------------
    // Authorization server metadata and pre-flight (RFC 8414)
    // -----------------------------------------------------------------------------------------

    /** The metadata fields this flow depends on. */
    private record Discovery(String issuer, String authorizationEndpoint, String tokenEndpoint) {}

    private static Discovery fetchDiscovery(String sessionBase) throws IOException, InterruptedException {
        val url = sessionBase + DISCOVERY_PATH;
        val httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        val httpReq = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(15))
            .header("Accept", "application/json")
            .GET()
            .build();
        val httpResp = httpClient.send(httpReq, HttpResponse.BodyHandlers.ofString());
        if (httpResp.statusCode() != 200) {
            throw new IOException("HTTP " + httpResp.statusCode() + " from " + url);
        }

        val doc = new ObjectMapper().readTree(httpResp.body());
        val discovery = new Discovery(
            doc.path("issuer").asText(""),
            doc.path("authorization_endpoint").asText(""),
            doc.path("token_endpoint").asText("")
        );
        if (discovery.issuer().isBlank() || discovery.authorizationEndpoint().isBlank() || discovery.tokenEndpoint().isBlank()) {
            throw new IOException("the metadata at " + url + " lacks issuer, authorization_endpoint or token_endpoint");
        }

        boolean supportsS256 = false;
        for (val method : doc.path("code_challenge_methods_supported")) {
            supportsS256 |= "S256".equals(method.asText());
        }
        if (!supportsS256) {
            throw new IOException("the server does not advertise PKCE S256 in " + url);
        }

        return discovery;
    }

    /**
     * Sends the authorize request without following redirects. A redirect means the server accepted the request and the
     * browser can take over. Anything else would leave the CLI waiting for a callback that never arrives.
     */
    private static Optional<String> probeAuthorize(String authorizeUrl) {
        try {
            val httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
            val httpReq = HttpRequest.newBuilder(URI.create(authorizeUrl))
                .timeout(Duration.ofSeconds(15))
                .GET()
                .build();
            val httpResp = httpClient.send(httpReq, HttpResponse.BodyHandlers.ofString());
            if (httpResp.statusCode() >= 300 && httpResp.statusCode() < 400) {
                return Optional.empty();
            }
            val detail = httpResp.body().lines().findFirst().map(String::strip).orElse("");
            return Optional.of("The login server rejected the authorization request (HTTP " + httpResp.statusCode() + ")"
                + (detail.isEmpty() ? "" : ": " + detail) + ".");
        } catch (IOException | IllegalArgumentException e) {
            return Optional.of("Could not reach the login server: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.of("Login was interrupted.");
        }
    }

    // -----------------------------------------------------------------------------------------
    // Back-channel token exchange
    // -----------------------------------------------------------------------------------------

    /** Exactly one of {@code accessToken} / {@code error} is non-null. */
    private record ExchangeOutcome(String accessToken, String refreshToken, Long expiresIn, String error) {
        static ExchangeOutcome ok(String accessToken, String refreshToken, Long expiresIn) { return new ExchangeOutcome(accessToken, refreshToken, expiresIn, null); }
        static ExchangeOutcome failure(String error) { return new ExchangeOutcome(null, null, null, error); }
    }

    private ExchangeOutcome doExchange(String tokenEndpoint, String code, String codeVerifier, String redirectUri, Optional<String> resource) {
        val form = "grant_type=authorization_code"
            + "&code=" + enc(code)
            + "&code_verifier=" + enc(codeVerifier)
            + "&client_id=" + enc(CLIENT_ID)
            + "&redirect_uri=" + enc(redirectUri)
            + resource.map(r -> "&resource=" + enc(r)).orElse("");

        try {
            val httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
            val httpReq = HttpRequest.newBuilder()
                .uri(URI.create(tokenEndpoint))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(form))
                .build();
            val httpResp = httpClient.send(httpReq, HttpResponse.BodyHandlers.ofString());

            val mapper = new ObjectMapper();
            if (httpResp.statusCode() != 200) {
                String detail = "HTTP " + httpResp.statusCode();
                try {
                    val node = mapper.readTree(httpResp.body());
                    val err = node.path("error").asText("");
                    val desc = node.path("error_description").asText("");
                    if (!err.isEmpty()) {
                        detail = err + (desc.isEmpty() ? "" : ": " + desc) + " (HTTP " + httpResp.statusCode() + ")";
                    }
                } catch (IOException ignored) {
                    // Non-JSON error body: the HTTP status is the best detail available and is reported below.
                }
                return ExchangeOutcome.failure("Token exchange failed: " + detail);
            }

            val body = mapper.readTree(httpResp.body());
            val accessToken = body.path("access_token").asText("");
            if (accessToken.isBlank()) {
                return ExchangeOutcome.failure("Token exchange succeeded but the response had no access_token.");
            }

            val refreshToken = body.hasNonNull("refresh_token") && !body.path("refresh_token").asText().isBlank()
                ? body.path("refresh_token").asText()
                : null;
            val expiresIn = body.hasNonNull("expires_in") && body.path("expires_in").isNumber()
                ? body.path("expires_in").asLong()
                : null;

            return ExchangeOutcome.ok(accessToken, refreshToken, expiresIn);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ExchangeOutcome.failure("Token exchange was interrupted.");
        } catch (IOException | IllegalArgumentException e) {
            return ExchangeOutcome.failure("Token exchange failed: " + e.getMessage());
        }
    }

    // -----------------------------------------------------------------------------------------
    // Credential Storage Selection
    // -----------------------------------------------------------------------------------------

    private boolean promptStorageChoice() {
        val manager = CredentialStorageFactory.get();
        if (manager instanceof FileFallbackStorage) {
            return false;
        }
        if (request.useKeychain().isPresent()) {
            return request.useKeychain().get();
        }
        if (ctx.isNotTty()) {
            return true;
        }

        val optionsList = List.of(
            new StorageChoice(manager.name() + " (Secure OS storage)", true),
            new StorageChoice("Configuration file (~/.astrarc)", false)
        );
        val options = NEList.parse(optionsList).orElse(null);
        if (options == null) {
            return true;
        }

        val chosen = ctx.console().select("Where would you like to save your credentials?")
            .options(options)
            .defaultOption(options.getFirst())
            .mapper(StorageChoice::label)
            .fallbackFlag("--keychain")
            .fix(ctx.originalArgs(), "--keychain")
            .clearAfterSelection();

        return chosen != null && chosen.useKeychain();
    }

    // -----------------------------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------------------------

    /**
     * Session-service base URL. {@code --login-url} / {@code ASTRA_LOGIN_URL} historically point at
     * {@code .../v1/login}; strip the versioned path so we can address the discovery document. A trailing slash
     * (including the issuer form {@code .../session-service/}) is removed so paths never end up as {@code //}.
     */
    private String sessionBase() {
        val configured = request.loginBaseUrl()
            .or(() -> Optional.ofNullable(System.getenv("ASTRA_LOGIN_URL")))
            .orElse(DEFAULT_LOGIN_URL);
        return configured.replaceFirst("/v?[0-9]+/.*$", "").replaceAll("/+$", "");
    }

    private static Optional<String> nonBlank(String s) {
        return (s == null || s.isBlank()) ? Optional.empty() : Optional.of(s);
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    private static int findFreePort() throws IOException {
        try (val socket = new ServerSocket(0)) {
            socket.setReuseAddress(true);
            return socket.getLocalPort();
        }
    }

    private static Map<String, String> parseQueryParams(String rawQuery) {
        val result = new HashMap<String, String>();
        if (rawQuery == null || rawQuery.isBlank()) {
            return result;
        }
        for (val pair : rawQuery.split("&")) {
            val kv = pair.split("=", 2);
            if (kv.length == 2) {
                result.putIfAbsent(
                    URLDecoder.decode(kv[0], StandardCharsets.UTF_8),
                    URLDecoder.decode(kv[1], StandardCharsets.UTF_8)
                );
            }
        }
        return result;
    }
}
