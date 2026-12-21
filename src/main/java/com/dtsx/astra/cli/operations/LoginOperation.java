package com.dtsx.astra.cli.operations;

import com.dtsx.astra.cli.core.CliContext;
import com.dtsx.astra.cli.core.config.AstraConfig;
import com.dtsx.astra.cli.core.config.AstraConfig.LoginGrant;
import com.dtsx.astra.cli.core.config.Profile;
import com.dtsx.astra.cli.core.config.ProfileName;
import com.dtsx.astra.cli.core.models.AstraToken;
import com.dtsx.astra.cli.core.output.ExitCode;
import com.dtsx.astra.cli.core.output.Hint;
import com.dtsx.astra.cli.operations.LoginOperation.LoginResult;
import com.dtsx.astra.cli.utils.DatabaseUrlUtils;
import com.dtsx.astra.cli.utils.JsonUtils;
import com.dtsx.astra.cli.utils.JwtUtils;
import com.dtsx.astra.cli.utils.WebLoginClient;
import com.dtsx.astra.sdk.utils.AstraEnvironment;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import lombok.Cleanup;
import lombok.RequiredArgsConstructor;
import lombok.val;

import java.io.IOException;
import java.net.InetSocketAddress;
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
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static com.dtsx.astra.cli.core.config.WebLoginRefresher.CLIENT_ID;

/**
 * Logs the user in through the browser so the CLI gets a short-lived OAuth token instead of a static AstraCS token.
 * The result is a profile in the config file holding the access token and, when the server issues them, its refresh token and expiry.
 * <p>
 * Uses the OAuth 2.0 Authorization Code flow with PKCE (RFC 7636, S256) and a loopback redirect (RFC 8252):
 *
 * <ol>
 *   <li>Read the authorization server metadata (RFC 8414, then OpenID Connect discovery) and check its {@code issuer} against the URL it came from.</li>
 *   <li>Generate a random {@code code_verifier}; derive {@code code_challenge = BASE64URL(SHA256(verifier))}.</li>
 *   <li>Open the discovered authorization endpoint in the browser with the challenge and a random {@code state}.</li>
 *   <li>Receive {@code ?code=&state=&iss=} on {@code http://127.0.0.1:<port>/callback}.</li>
 *   <li>Exchange the code + verifier at the discovered token endpoint (back channel) for a Bearer JWT, which becomes the profile token.</li>
 * </ol>
 */
@RequiredArgsConstructor
public class LoginOperation implements Operation<LoginResult> {
    private static final int TIMEOUT_SECONDS = 300;
    private static final String CALLBACK_PATH = "/callback";
    private static final String OAUTH_METADATA_PATH = "/.well-known/oauth-authorization-server";
    private static final String OIDC_METADATA_PATH = "/.well-known/openid-configuration";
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

    private static final String FAILURE_HTML = """
        <!doctype html>
        <html><head><title>Astra CLI Login</title></head>
        <body style="font-family:sans-serif;text-align:center;padding-top:80px">
          <h2>✗ Login failed</h2>
          <p>{{message}}</p>
          <p>See the terminal for details.</p>
        </body></html>
        """;

    private static final String NOT_COMPLETED_HTML = """
        <!doctype html>
        <html><head><title>Astra CLI Login</title></head>
        <body style="font-family:sans-serif;text-align:center;padding-top:80px">
          <h2>Login was not completed</h2>
          <p>Return to the terminal for details.</p>
        </body></html>
        """;

    private final CliContext ctx;
    private final LoginRequest request;
    private final Consumer<String> openBrowser;

    /**
     * What the user asked for with {@code astra config login}. Everything here is a request; the choices made in the browser decide what is granted.
     *
     * @param loginBaseUrl Overrides the login URL (otherwise {@code ASTRA_LOGIN_URL}, then the production login); its origin is the issuer the authorization server metadata must match.
     * @param profileName  Profile to create or overwrite. Empty means {@code default}.
     * @param setAsDefault Whether the new profile also becomes the default profile.
     * @param resource     RFC 8707 resource indicator to send. Overrides the one derived from {@code database}; with neither, no resource is sent.
     * @param database     Database endpoint to request; the database URL derived from it is sent as the {@code resource}.
     * @param scope        Space-delimited scope to request; when empty no {@code scope} is sent and the role picked on the consent page decides.
     *                     There is no role option: the session-service reads no role on authorize.
     */
    public record LoginRequest(
        Optional<String> loginBaseUrl,
        Optional<ProfileName> profileName,
        boolean setAsDefault,
        Optional<String> resource,
        Optional<String> database,
        Optional<String> scope
    ) {}

    /** Outcome of {@link #execute()}. */
    public sealed interface LoginResult {}
    /** The profile was saved; {@code requestedScope} and {@code grantedScope} let the caller show when the browser choices narrowed the request. */
    public record LoginSuccess(ProfileName profileName, boolean isDefault, Optional<String> requestedScope, Optional<String> grantedScope) implements LoginResult {}
    /** The browser step was not completed in time, or the thread was interrupted. */
    public record LoginCancelled() implements LoginResult {}
    /** Login failed; {@code message} says why and is safe to show to the user. */
    public record LoginError(String message, List<Hint> hints, ExitCode exitCode) implements LoginResult {
        public LoginError(String message) {
            this(message, List.of(), ExitCode.ILLEGAL_OPERATION);
        }

        public LoginError(String message, List<Hint> hints) {
            this(message, hints, ExitCode.ILLEGAL_OPERATION);
        }
    }

    /** What the loopback server captured from the browser redirect. */
    private record CallbackParams(Optional<String> code, Optional<String> state, Optional<String> error, Optional<String> errorDescription, Optional<String> iss) {}

    @Override
    public LoginResult execute() {
        val config = AstraConfig.readAstraConfigFile(ctx, null, true);
        val configFileOpt = config.backingFile().equals(AstraConfig.resolveDefaultAstraConfigFile(ctx))
            ? ""
            : " -cf " + config.backingFile();

        if (request.profileName().isEmpty() && config.profileExists(ProfileName.DEFAULT)) {
            return new LoginError(
                "A default profile already exists in the configuration file. Please provide a profile name with --name <profile>.",
                List.of(new Hint("Log in with a profile name:", "${cli.name} config login --name <profile>" + configFileOpt)),
                ExitCode.VALIDATION_ISSUE
            );
        }

        val profileName = request.profileName().orElse(ProfileName.DEFAULT);
        val astraCsError = astraCsProfileError(config, profileName);
        if (astraCsError.isPresent()) {
            return astraCsError.get();
        }

        // RFC 8707: request the database via the resource parameter, sent on both the authorization
        // and the token request. The user's choices in the browser decide what the token is granted; the CLI does not control it.
        final Optional<String> resource;
        try {
            resource = request.resource().or(() -> request.database().map(DatabaseUrlUtils::databaseUrl));
        } catch (IllegalArgumentException e) {
            return new LoginError(e.getMessage());
        }

        val scope = request.scope()
            .map(s -> String.join(" ", s.trim().split("\\s+")))
            .filter(s -> !s.isEmpty());

        val issuer = issuerUrl();
        ctx.log().debug("Login: profile=", profileName.unwrap(), " issuer=", issuer,
            " resource=", resource.orElse("<none>"), " scope=", scope.orElse("<none>"));

        final Discovery discovery;
        try {
            discovery = fetchDiscovery(issuer);
        } catch (IOException | IllegalArgumentException e) {
            ctx.log().debug("Login: discovery failed: ", e.getMessage());
            return new LoginError("Could not load the login server metadata for " + issuer + ": " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new LoginCancelled();
        }
        ctx.log().debug("Login: discovery ok issuer=", discovery.issuer(),
            " authorization_endpoint=", discovery.authorizationEndpoint(),
            " token_endpoint=", discovery.tokenEndpoint(),
            " revocation_endpoint=", discovery.revocationEndpoint() != null ? discovery.revocationEndpoint() : "<none>");

        val codeVerifier = generateCodeVerifier();
        val codeChallenge = computeCodeChallenge(codeVerifier);
        val expectedState = randomUrlSafe(32);

        val callbackHolder = new AtomicReference<CallbackParams>();
        // The first callback's browser request stays open until the final outcome is known, then gets the matching page.
        val pendingExchange = new AtomicReference<HttpExchange>();
        val latch = new CountDownLatch(1);

        HttpServer server;
        try {
            // Port 0: the server picks a free port itself, so nothing can take it between choosing and binding.
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException e) {
            return new LoginError("Could not start local callback server: " + e.getMessage());
        }
        val redirectUri = "http://127.0.0.1:" + server.getAddress().getPort() + CALLBACK_PATH;

        server.createContext(CALLBACK_PATH, exchange -> {
            val params = parseQueryParams(Optional.ofNullable(exchange.getRequestURI().getRawQuery()).orElse(""));
            val callback = new CallbackParams(
                nonBlank(params.get("code")),
                nonBlank(params.get("state")),
                nonBlank(params.get("error")),
                nonBlank(params.get("error_description")),
                nonBlank(params.get("iss"))
            );
            // Never log the code or the state value, only whether they are present.
            ctx.log().debug("Login: callback received code=", callback.code().isPresent() ? "present" : "absent",
                " state=", callback.state().isPresent() ? "present" : "absent",
                " iss=", callback.iss().orElse("<none>"),
                " error=", callback.error().orElse("<none>"),
                " error_description=", callback.errorDescription().orElse("<none>"));

            // Only the first callback counts; a stray request must not overwrite a valid one.
            if (callbackHolder.compareAndSet(null, callback)) {
                // Leave the request open (no headers sent): the main thread answers it once the real outcome is known.
                pendingExchange.set(exchange);
                latch.countDown();
                return;
            }

            sendHtml(exchange, ERROR_HTML);
        });

        server.setExecutor(Executors.newSingleThreadExecutor(r -> {
            val t = new Thread(r, "astra-cli-login-callback");
            t.setDaemon(true);
            return t;
        }));
        server.start();

        // Stays null on every path that ends without a final outcome (timeout, interrupt, exception); the browser then gets the generic page.
        LoginResult result = null;
        try {
            val sep = discovery.authorizationEndpoint().contains("?") ? "&" : "?";
            val authorizeUrl = discovery.authorizationEndpoint()
                + sep
                + "response_type=code"
                + "&client_id=" + enc(CLIENT_ID)
                + "&redirect_uri=" + enc(redirectUri)
                + "&state=" + enc(expectedState)
                + "&code_challenge=" + enc(codeChallenge)
                + "&code_challenge_method=S256"
                + scope.map(s -> "&scope=" + enc(s)).orElse("")
                + resource.map(r -> "&resource=" + enc(r)).orElse("");

            ctx.log().debug("Login: authorize request redirect_uri=", redirectUri, " scope=", scope.orElse("<none>"),
                " resource=", resource.orElse("<none>"), " code_challenge_method=S256");

            val probeError = probeAuthorize(authorizeUrl);
            if (probeError.isPresent()) {
                return new LoginError(probeError.get());
            }

            if (resource.isEmpty()) {
                ctx.console().println("Note: no --database was given, so no database is requested on the login. Your choices in the browser decide what the token is granted.");
                ctx.console().println("To request a database, run login again with --database <endpoint>.");
                ctx.console().println();
            }

            ctx.console().println("Opening browser to complete login...");
            ctx.console().println("If a browser window does not open, visit:");
            ctx.console().println("  " + authorizeUrl);
            ctx.console().println();

            openBrowser.accept(authorizeUrl);

            if (!latch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                return new LoginCancelled();
            }

            result = completeLogin(callbackHolder.get(), discovery, expectedState, codeVerifier, redirectUri, scope, resource, profileName);
            return result;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new LoginCancelled();
        } finally {
            // Answer the browser first: stop() would otherwise close the still-open connection.
            respondToBrowser(pendingExchange.get(), result);
            server.stop(1);
        }
    }

    /** Everything that happens after the browser redirect arrives: validation, token exchange and saving the profile. */
    private LoginResult completeLogin(
        CallbackParams callback,
        Discovery discovery,
        String expectedState,
        String codeVerifier,
        String redirectUri,
        Optional<String> scope,
        Optional<String> resource,
        ProfileName profileName
    ) {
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

        // The profile is checked again because the browser step can take minutes, and the config is read before the code is spent
        // so that the only thing left to fail after the tokens exist is the save below.
        val config = AstraConfig.readAstraConfigFile(ctx, null, true);
        val astraCsError = astraCsProfileError(config, profileName);
        if (astraCsError.isPresent()) {
            return astraCsError.get();
        }

        // Profiles that hold a copy of the login being replaced (the default one, see setDefault) would otherwise keep its old token.
        val copiesOfReplacedLogin = config.profilesSharingLogin(profileName).stream()
            .filter(name -> !name.equals(profileName))
            .toList();

        // The login being replaced stays valid at the server until it is revoked. It is revoked with its own stored grant,
        // because this login may have been made against a different login URL.
        val replacedLogin = config.lookupProfile(profileName)
            .filter(Profile::isSessionToken)
            .map(old -> new ReplacedLogin(LogoutOperation.tokenToRevoke(config, profileName, old), config.lookupLoginGrant(profileName)));

        val exchange = doExchange(discovery.tokenEndpoint(), callback.code().get(), codeVerifier, redirectUri, resource);
        if (exchange.error() != null) {
            return new LoginError(exchange.error());
        }

        final LoginSuccess success;
        try {
            val token = AstraToken.mkUnsafe(exchange.accessToken());
            val env = resource.map(DatabaseUrlUtils::environmentOf).orElse(AstraEnvironment.PROD);
            val expiresAt = exchange.expiresIn() != null ? Instant.now().plusSeconds(exchange.expiresIn()) : null;

            val grant = new LoginGrant(
                scope,
                resource,
                grantedScope(exchange.accessToken(), exchange.scope()),
                JwtUtils.audiences(exchange.accessToken()),
                discovery.authorizationEndpoint(),
                discovery.tokenEndpoint(),
                Optional.ofNullable(discovery.revocationEndpoint())
            );

            config.modify(modCtx -> {
                modCtx.deleteProfile(profileName);
                modCtx.createWebProfile(profileName, token, exchange.refreshToken(), expiresAt, env);
                modCtx.setLoginGrant(profileName, grant);
                copiesOfReplacedLogin.forEach(copy -> modCtx.copyProfile(profileName, copy));
                if (request.setAsDefault() && !profileName.isDefault()) {
                    modCtx.setDefault(profileName);
                }
            });

            val isDefault = profileName.isDefault() || request.setAsDefault();
            success = new LoginSuccess(profileName, isDefault, scope, grantedScope(exchange.accessToken(), exchange.scope()));
        } catch (Exception e) {
            revokeAfterFailedSave(discovery, exchange);
            throw e;
        }

        // Only now that the new login is saved: a failed revoke must not cost the user the new login, so it is not reported.
        replacedLogin.ifPresent(this::revokeReplacedLogin);
        return success;
    }

    /** The token and stored grant of the login that the new one replaces. */
    private record ReplacedLogin(String token, Optional<LoginGrant> grant) {}

    private void revokeReplacedLogin(ReplacedLogin replaced) {
        val revocation = LogoutOperation.revoke(
            (grant, token) -> new WebLoginClient(ctx, grant.tokenEndpoint(), grant.revokeEndpoint().orElse(null)).revoke(token, CLIENT_ID),
            replaced.grant(),
            replaced.token()
        );
        ctx.log().debug("Login: revoking the replaced login: ", revocation.name());
    }

    private Optional<LoginError> astraCsProfileError(AstraConfig config, ProfileName profileName) {
        val existing = config.lookupProfile(profileName);

        if (existing.isPresent() && !existing.get().isSessionToken()) {
            return Optional.of(new LoginError("Profile '" + profileName.unwrap() + "' holds an AstraCS token (ASTRA_DB_APPLICATION_TOKEN), which login does not overwrite. "
                + "Use --name <other-profile> to log in under a different profile name."));
        }

        if (request.setAsDefault() && !profileName.isDefault()) {
            val defaultProfile = config.lookupProfile(ProfileName.DEFAULT);
            if (defaultProfile.isPresent() && !defaultProfile.get().isSessionToken()) {
                val tokenDuplicateExists = config.profiles().stream()
                    .anyMatch(p -> !p.isDefault() && p.token().equals(defaultProfile.get().token()));
                if (!tokenDuplicateExists) {
                    return Optional.of(new LoginError("Profile 'default' holds an AstraCS token (ASTRA_DB_APPLICATION_TOKEN), which login does not overwrite. "
                        + "Omit --default to log in without overwriting the default profile."));
                }
            }
        }

        return Optional.empty();
    }

    /** The server has issued a token that will not be saved, so revoke it, and say so when that is not possible. */
    private void revokeAfterFailedSave(Discovery discovery, ExchangeOutcome exchange) {
        val tokenToRevoke = exchange.refreshToken() != null ? exchange.refreshToken() : exchange.accessToken();

        if (discovery.revocationEndpoint() == null) {
            ctx.log().warn("The login profile could not be saved, and the login server does not advertise a revocation endpoint, so the token it issued stays valid until it expires.");
            return;
        }
        try {
            new WebLoginClient(ctx, discovery.tokenEndpoint(), discovery.revocationEndpoint()).revoke(tokenToRevoke, CLIENT_ID);
        } catch (Exception revokeEx) {
            ctx.log().warn("The login profile could not be saved, and the login server could not revoke the token it issued, so it stays valid until it expires.");
            ctx.log().debug("Login: revoke after failed save: ", revokeEx.getMessage());
        }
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

    /** The metadata fields this flow depends on. {@code revocationEndpoint} is null when the server advertises none. */
    private record Discovery(String issuer, String authorizationEndpoint, String tokenEndpoint, String revocationEndpoint) {}

    /** The issuer is always a host-only origin (see {@link #issuerFor}), so these are the two addresses the spec lists for it. */
    private static List<String> discoveryUrls(String issuer) {
        return List.of(issuer + OAUTH_METADATA_PATH, issuer + OIDC_METADATA_PATH);
    }

    /** {@code https}, except that plain {@code http} is accepted for a loopback host (RFC 8252 §8.3), which is how the tests run a fake server. */
    private static void requireSecure(String what, String url) throws IOException {
        final URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException e) {
            throw new IOException(what + " is not a valid URL: " + url);
        }
        val scheme = uri.getScheme();
        val loopback = List.of("127.0.0.1", "localhost", "[::1]").contains(uri.getHost());

        if (!"https".equalsIgnoreCase(scheme) && !("http".equalsIgnoreCase(scheme) && loopback)) {
            throw new IOException(what + " must use https: " + url);
        }
    }

    private static void requireSecureSameOrigin(String what, String endpoint, String issuer) throws IOException {
        requireSecure(what, endpoint);
        if (!issuerFor(endpoint).equalsIgnoreCase(issuer)) {
            throw new IOException(what + " " + endpoint + " is not on the issuer " + issuer + "; refusing to use it");
        }
    }

    private static Discovery fetchDiscovery(String issuer) throws IOException, InterruptedException {
        requireSecure("the login URL", issuer);
        @Cleanup val httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        val tried = new ArrayList<String>();

        for (val url : discoveryUrls(issuer)) {
            val httpReq = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(15))
                .header("Accept", "application/json")
                .GET()
                .build();

            HttpResponse<String> httpResp;
            try {
                httpResp = httpClient.send(httpReq, HttpResponse.BodyHandlers.ofString());
            } catch (IOException e) {
                tried.add(url + " (" + e.getMessage() + ")");
                continue;
            }

            if (httpResp.statusCode() != 200) {
                tried.add(url + " (HTTP " + httpResp.statusCode() + ")");
                continue;
            }
            return parseDiscovery(url, issuer, httpResp.body());
        }

        throw new IOException("no authorization server metadata was found; tried " + String.join(", ", tried));
    }

    private static Discovery parseDiscovery(String url, String issuer, String body) throws IOException {
        val doc = JsonUtils.objectMapper().readTree(body);
        val discovery = new Discovery(
            doc.path("issuer").asText(""),
            doc.path("authorization_endpoint").asText(""),
            doc.path("token_endpoint").asText(""),
            nonBlank(doc.path("revocation_endpoint").asText("")).orElse(null)
        );
        if (discovery.issuer().isBlank() || discovery.authorizationEndpoint().isBlank() || discovery.tokenEndpoint().isBlank()) {
            throw new IOException("the metadata at " + url + " lacks issuer, authorization_endpoint or token_endpoint");
        }
        if (!discovery.issuer().equals(issuer)) {
            throw new IOException("the metadata at " + url + " names the issuer " + discovery.issuer() + ", not " + issuer + "; refusing to use it");
        }
        // The code and the verifier are sent to these endpoints, so a server may not point them at another host or at plain http.
        requireSecureSameOrigin("authorization_endpoint", discovery.authorizationEndpoint(), issuer);
        requireSecureSameOrigin("token_endpoint", discovery.tokenEndpoint(), issuer);
        if (discovery.revocationEndpoint() != null) {
            requireSecureSameOrigin("revocation_endpoint", discovery.revocationEndpoint(), issuer);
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
    private Optional<String> probeAuthorize(String authorizeUrl) {
        try {
            @Cleanup val httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
            val httpReq = HttpRequest.newBuilder(URI.create(authorizeUrl))
                .timeout(Duration.ofSeconds(15))
                .GET()
                .build();
            val httpResp = httpClient.send(httpReq, HttpResponse.BodyHandlers.ofString());
            ctx.log().debug("Login: authorize probe HTTP ", String.valueOf(httpResp.statusCode()));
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

    /** Exactly one of {@code accessToken} / {@code error} is non-null. {@code scope} is the token response's, when it has one. */
    private record ExchangeOutcome(String accessToken, String refreshToken, Long expiresIn, String scope, String error) {
        static ExchangeOutcome ok(String accessToken, String refreshToken, Long expiresIn, String scope) { return new ExchangeOutcome(accessToken, refreshToken, expiresIn, scope, null); }
        static ExchangeOutcome failure(String error) { return new ExchangeOutcome(null, null, null, null, error); }
    }

    private ExchangeOutcome doExchange(String tokenEndpoint, String code, String codeVerifier, String redirectUri, Optional<String> resource) {
        val form = "grant_type=authorization_code"
            + "&code=" + enc(code)
            + "&code_verifier=" + enc(codeVerifier)
            + "&client_id=" + enc(CLIENT_ID)
            + "&redirect_uri=" + enc(redirectUri)
            + resource.map(r -> "&resource=" + enc(r)).orElse("");

        ctx.log().debug("Login: POST ", tokenEndpoint, " grant_type=authorization_code resource=", resource.orElse("<none>"));
        try {
            @Cleanup val httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
            val httpReq = HttpRequest.newBuilder()
                .uri(URI.create(tokenEndpoint))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(form))
                .build();
            val httpResp = httpClient.send(httpReq, HttpResponse.BodyHandlers.ofString());
            ctx.log().debug("Login: token endpoint HTTP ", String.valueOf(httpResp.statusCode()));

            val mapper = JsonUtils.objectMapper();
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
                ctx.log().debug("Login: token exchange failed: ", detail);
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

            ctx.log().debug("Login: token response scope=", body.path("scope").asText("<not reported>"),
                " expires_in=", String.valueOf(expiresIn),
                " refresh_token=", refreshToken != null ? "present" : "absent");
            logTokenClaims(accessToken);

            return ExchangeOutcome.ok(accessToken, refreshToken, expiresIn, nonBlank(body.path("scope").asText("")).orElse(null));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ExchangeOutcome.failure("Token exchange was interrupted.");
        } catch (IOException | IllegalArgumentException e) {
            return ExchangeOutcome.failure("Token exchange failed: " + e.getMessage());
        }
    }

    // -----------------------------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------------------------

    /** Debug-logs the audience and scope claims of the access token. Never logs the token or identity claims. */
    private void logTokenClaims(String jwt) {
        try {
            val parts = jwt.split("\\.");
            if (parts.length < 2) {
                ctx.log().debug("Login: access token is not a JWT, claims not inspected");
                return;
            }
            val claims = JsonUtils.objectMapper().readTree(Base64.getUrlDecoder().decode(parts[1]));
            ctx.log().debug("Login: token claims iss=", claims.path("iss").asText("<none>"),
                " aud=", claims.path("aud").toString(),
                " scope=", claims.path("scope").asText("<none>"),
                " scp=", claims.path("scp").isMissingNode() ? "<none>" : claims.path("scp").toString(),
                " exp=", claims.path("exp").asText("<none>"));
        } catch (Exception e) {
            ctx.log().debug("Login: could not decode the access token claims: ", e.getMessage());
        }
    }

    /** The scopes the server granted: the JWT's {@code scp} claim, else its {@code scope} claim, else the token response's {@code scope}. */
    private static Optional<String> grantedScope(String jwt, String responseScope) {
        try {
            val parts = jwt.split("\\.");
            if (parts.length >= 2) {
                val claims = JsonUtils.objectMapper().readTree(Base64.getUrlDecoder().decode(parts[1]));
                for (val claim : List.of("scp", "scope")) {
                    val joined = new ArrayList<String>();
                    if (claims.path(claim).isArray()) {
                        claims.path(claim).forEach(s -> joined.add(s.asText()));
                    } else {
                        joined.add(claims.path(claim).asText(""));
                    }
                    val scopes = nonBlank(String.join(" ", joined).trim());
                    if (scopes.isPresent()) {
                        return scopes;
                    }
                }
            }
        } catch (IOException | IllegalArgumentException ignored) {
            // not a readable JWT; the token response's scope is the only source left
        }
        return nonBlank(responseScope);
    }

    private String issuerUrl() {
        return issuerFor(request.loginBaseUrl()
            .or(() -> Optional.ofNullable(System.getenv("ASTRA_LOGIN_URL")))
            .orElse(DEFAULT_LOGIN_URL));
    }

    /**
     * The authorization server issuer is the host-only origin of the login URL, such as
     * {@code https://host} for {@code https://host/session-service/v1/login}. The metadata is served at the root of
     * that origin ({@code /.well-known/...}); the authorize, token and revoke endpoints may sit under a path, and
     * the CLI reads them from the metadata, so the login URL's path is ignored. A value that is not an absolute URL
     * is returned unchanged (minus trailing slashes) so discovery reports the error.
     */
    public static String issuerFor(String loginUrl) {
        val trimmed = loginUrl.strip();
        try {
            val uri = URI.create(trimmed);
            if (uri.getScheme() != null && uri.getRawAuthority() != null) {
                return uri.getScheme() + "://" + uri.getRawAuthority();
            }
        } catch (IllegalArgumentException ignored) {
            // fall through; discovery reports the unusable URL
        }
        return trimmed.replaceAll("/+$", "");
    }

    /** The page matching the final outcome; anything other than success or an error (including no outcome at all) is "not completed". */
    private static String pageFor(LoginResult result) {
        return switch (result) {
            case LoginSuccess ignored -> SUCCESS_HTML;
            case LoginError error -> FAILURE_HTML.replace("{{message}}", escapeHtml(error.message()));
            case null, default -> NOT_COMPLETED_HTML;
        };
    }

    private static String escapeHtml(String s) {
        val sb = new StringBuilder(s.length());
        for (val c : s.toCharArray()) {
            switch (c) {
                case '&' -> sb.append("&amp;");
                case '<' -> sb.append("&lt;");
                case '>' -> sb.append("&gt;");
                case '"' -> sb.append("&quot;");
                case '\'' -> sb.append("&#39;");
                default -> sb.append(c);
            }
        }
        return sb.toString();
    }

    /** Answers the browser request held open for the callback. Safe with no pending exchange or a client that has gone away. */
    private void respondToBrowser(HttpExchange exchange, LoginResult result) {
        if (exchange == null) {
            return;
        }
        try {
            sendHtml(exchange, pageFor(result));
        } catch (IOException | RuntimeException e) {
            ctx.log().debug("Login: could not answer the browser: ", e.getMessage());
        } finally {
            exchange.close();
        }
    }

    private static void sendHtml(HttpExchange exchange, String html) throws IOException {
        val bytes = html.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(200, bytes.length);
        try (val os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static Optional<String> nonBlank(String s) {
        return (s == null || s.isBlank()) ? Optional.empty() : Optional.of(s);
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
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
