package com.dtsx.astra.cli.operations;

import com.datastax.astra.internal.api.AstraApiEndpoint;
import com.dtsx.astra.cli.core.CliContext;
import com.dtsx.astra.cli.core.config.AstraConfig;
import com.dtsx.astra.cli.core.config.AstraConfig.LoginGrant;
import com.dtsx.astra.cli.core.config.Profile;
import com.dtsx.astra.cli.core.config.ProfileName;
import com.dtsx.astra.cli.core.models.DbRef;
import com.dtsx.astra.cli.core.models.RefreshToken;
import com.dtsx.astra.cli.core.models.SessionToken;
import com.dtsx.astra.cli.core.output.ExitCode;
import com.dtsx.astra.cli.core.output.Hint;
import com.dtsx.astra.cli.gateways.weblogin.WebLoginGateway;
import com.dtsx.astra.cli.operations.LoginOperation.LoginResult;
import com.dtsx.astra.cli.utils.HttpUtils;
import com.dtsx.astra.cli.utils.JsonUtils;
import com.dtsx.astra.cli.utils.JwtUtils;
import com.dtsx.astra.sdk.utils.ApiLocator;
import com.dtsx.astra.sdk.utils.AstraEnvironment;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import lombok.Cleanup;
import lombok.RequiredArgsConstructor;
import lombok.val;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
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
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static com.dtsx.astra.cli.core.config.WebLoginRefresher.CLIENT_ID;

/**
 * Logs the user in through the browser so the CLI gets a short-lived OAuth token instead of a static AstraCS token.
 * The result is a profile in the config file holding the access token, its refresh token and its expiry.
 * <p>
 * Uses the OAuth 2.0 Authorization Code flow with PKCE (RFC 7636, S256) and a loopback redirect (RFC 8252):
 *
 * <ol>
 *   <li>Read the authorization server metadata (RFC 8414) and check its {@code issuer} against the URL it came from.</li>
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
    private static final String METADATA_PATH = "/.well-known/oauth-authorization-server";
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private static final String SUCCESS_HTML = """
        <!doctype html>
        <html><head><title>Astra CLI Login</title></head>
        <body style="font-family:sans-serif;text-align:center;padding-top:80px">
          <h2>Astra CLI Login</h2>
          <p>You may close this page and return to the terminal.</p>
        </body></html>
        """;

    private static final String ERROR_HTML = """
        <!doctype html>
        <html><head><title>Astra CLI Login</title></head>
        <body style="font-family:sans-serif;text-align:center;padding-top:80px">
          <h2>✗ Login failed</h2>
          <p>The login request was rejected. Return to the terminal for details.</p>
        </body></html>
        """;

    private final CliContext ctx;
    private final WebLoginGateway webLoginGateway;
    private final LoginRequest request;
    private final Consumer<String> openBrowser;

    /**
     * What the user asked for with {@code astra config login}. Everything here is a request; the consent screen can narrow what is granted.
     *
     * @param loginBaseUrl Overrides the login URL of the environment; its origin is the issuer the authorization server metadata must match.
     * @param profileName  Profile to create or overwrite. Empty means the login profile already held for the org, else a new one named after the org, else {@code default}.
     * @param setAsDefault Whether the new profile also becomes the default profile.
     * @param resource     RFC 8707 resource indicator to send. Overrides the ones derived from {@code database}; with neither, no resource is sent.
     * @param database     Database endpoints to request; the database URL derived from each is sent as a {@code resource}.
     * @param scope        Space-delimited scope to request; when empty no {@code scope} is sent and the role picked on the consent page decides.
     *                     There is no role option: the session-service reads no role on authorize.
     * @param env          Astra environment to log in to; when empty, the environment of the database endpoints, else PROD. Selects the login URL unless {@code loginBaseUrl} is given.
     */
    public record LoginRequest(
        Optional<String> loginBaseUrl,
        Optional<ProfileName> profileName,
        boolean setAsDefault,
        Optional<String> resource,
        List<String> database,
        Optional<String> scope,
        Optional<AstraEnvironment> env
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

        val astraCsError = astraCsProfileError(config);
        if (astraCsError.isPresent()) {
            return astraCsError.get();
        }

        // RFC 8707: request the databases via the resource parameter, repeated once per database and sent on both the authorization
        // and the token request. The consent screen can preselect or narrow them; the CLI does not control what is granted.
        final List<String> resources;
        final AstraEnvironment env;
        try {
            val endpoints = request.database().stream().map(LoginOperation::parseDatabaseEndpoint).toList();
            env = resolveEnvironment(endpoints);
            resources = request.resource().map(List::of)
                .orElseGet(() -> endpoints.stream().map(LoginOperation::databaseUrl).distinct().toList());
        } catch (IllegalArgumentException e) {
            return new LoginError(e.getMessage());
        }

        val loginUrl = request.loginBaseUrl().or(env::getLoginUrl);
        if (loginUrl.isEmpty()) {
            return new LoginError("The " + env + " environment has no built-in login server; pass --login-url <url> to log in to it.");
        }

        val scope = request.scope()
            .map(s -> String.join(" ", s.trim().split("\\s+")))
            .filter(s -> !s.isEmpty());

        val issuer = issuerFor(loginUrl.get());
        ctx.log().debug("Login: profile=", request.profileName().map(ProfileName::unwrap).orElse("<picked after login>"), " issuer=", issuer,
            " resource=", resources.isEmpty() ? "<none>" : String.join(" ", resources), " scope=", scope.orElse("<none>"));

        final Discovery discovery;
        try {
            discovery = fetchDiscovery(issuer);
        } catch (IOException | IllegalArgumentException e) {
            ctx.log().exception("Login: discovery failed", e);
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
            val params = HttpUtils.formDecode(Optional.ofNullable(exchange.getRequestURI().getRawQuery()).orElse(""));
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

            // The browser gets its page right away; the terminal reports the outcome.
            sendHtml(exchange, callback.error().isPresent() ? ERROR_HTML : SUCCESS_HTML);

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
            val sep = discovery.authorizationEndpoint().contains("?") ? "&" : "?";

            val authorizeParams = new ArrayList<Map.Entry<String, String>>(List.of(
                Map.entry("response_type", "code"),
                Map.entry("client_id", CLIENT_ID),
                Map.entry("redirect_uri", redirectUri),
                Map.entry("state", expectedState),
                Map.entry("code_challenge", codeChallenge),
                Map.entry("code_challenge_method", "S256")
            ));
            scope.ifPresent(sc -> authorizeParams.add(Map.entry("scope", sc)));
            resources.forEach(r -> authorizeParams.add(Map.entry("resource", r)));

            val authorizeUrl = discovery.authorizationEndpoint() + sep + HttpUtils.formEncode(authorizeParams);

            ctx.log().debug("Login: authorize request redirect_uri=", redirectUri, " scope=", scope.orElse("<none>"),
                " resource=", resources.isEmpty() ? "<none>" : String.join(" ", resources), " code_challenge_method=S256");

            if (resources.isEmpty()) {
                ctx.console().println("Note: no --db-endpoint was given, so no database is requested on the login; you can choose in the browser.");
                ctx.console().println("To request a database, run login again with --db-endpoint <endpoint>.");
                ctx.console().println();
            }

            ctx.console().println("Opening browser to complete login...");
            ctx.console().println("If a browser window does not open, visit:");
            ctx.console().println("  " + authorizeUrl);
            ctx.console().println();
            ctx.console().println("Waiting for you to finish logging in in the browser (press Ctrl+C to cancel; this times out in " + TIMEOUT_SECONDS / 60 + " minutes)...");
            ctx.console().println();

            openBrowser.accept(authorizeUrl);

            if (!latch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                return new LoginCancelled();
            }

            return completeLogin(callbackHolder.get(), discovery, expectedState, codeVerifier, redirectUri, scope, resources, env, configFileOpt);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new LoginCancelled();
        } finally {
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
        List<String> resources,
        AstraEnvironment env,
        String configFileOpt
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
        val astraCsError = astraCsProfileError(config);
        if (astraCsError.isPresent()) {
            return astraCsError.get();
        }

        val exchange = doExchange(discovery.tokenEndpoint(), callback.code().get(), codeVerifier, redirectUri, resources);
        if (exchange.error() != null) {
            return new LoginError(exchange.error());
        }

        final LoginSuccess success;
        final Optional<ReplacedLogin> replacedLogin;
        try {
            val target = request.profileName().or(() -> pickProfile(config, env, exchange.accessToken(), exchange.orgName()));

            if (target.isEmpty()) {
                revokeAfterFailedSave(discovery, exchange);
                return new LoginError(
                    "Could not tell which profile to save this login to, and a default profile already exists. Please provide a profile name.",
                    List.of(new Hint("Log in with a profile name:", "${cli.name} config login <profile>" + configFileOpt)),
                    ExitCode.VALIDATION_ISSUE
                );
            }

            val savedName = target.get();
            // without a name, the first profile to be saved also becomes the default
            val makeDefault = request.setAsDefault() || (request.profileName().isEmpty() && !config.profileExists(ProfileName.DEFAULT));

            // Profiles that hold a copy of the login being replaced (the default one, see setDefault) would otherwise keep its old token.
            val copiesOfReplacedLogin = config.profilesSharingLogin(savedName).stream()
                .filter(name -> !name.equals(savedName))
                .toList();

            // The login being replaced stays valid at the server until it is revoked. It is revoked with its own stored grant,
            // because this login may have been made against a different login URL.
            replacedLogin = config.lookupProfile(savedName)
                .filter(Profile::isSessionToken)
                .map(old -> new ReplacedLogin(LogoutOperation.tokenToRevoke(config, savedName, old), config.lookupLoginGrant(savedName)));

            val token = exchange.accessToken();
            val expiresAt = Instant.now().plusSeconds(exchange.expiresIn());

            val grant = new LoginGrant(
                scope,
                resources,
                grantedScope(exchange.accessToken().unsafeUnwrap(), exchange.scope()),
                JwtUtils.audiences(exchange.accessToken().unsafeUnwrap()),
                discovery.authorizationEndpoint(),
                discovery.tokenEndpoint(),
                Optional.ofNullable(discovery.revocationEndpoint())
            );

            config.modify(modCtx -> {
                modCtx.deleteProfile(savedName);
                modCtx.createWebProfile(savedName, token, exchange.refreshToken(), expiresAt, env);
                modCtx.setLoginGrant(savedName, grant);
                copiesOfReplacedLogin.forEach(copy -> modCtx.copyProfile(savedName, copy));
                if (makeDefault && !savedName.isDefault()) {
                    modCtx.setDefault(savedName);
                }
            });

            val isDefault = savedName.isDefault() || makeDefault || copiesOfReplacedLogin.contains(ProfileName.DEFAULT);
            success = new LoginSuccess(savedName, isDefault, scope, grantedScope(exchange.accessToken().unsafeUnwrap(), exchange.scope()));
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
            (grant, token) -> webLoginGateway.revoke(grant.revokeEndpoint().orElse(null), token, CLIENT_ID),
            replaced.grant(),
            replaced.token()
        );
        ctx.log().debug("Login: revoking the replaced login: ", revocation.name());
    }

    /**
     * The profile for a login without a name: the login profile already held for this org and environment, whatever it
     * is called now, else a new one named after the org, else {@code default}. Empty when all of those are unavailable.
     * Never a profile holding an AstraCS token.
     */
    private Optional<ProfileName> pickProfile(AstraConfig config, AstraEnvironment env, SessionToken accessToken, Optional<String> orgName) {
        val orgProfileName = orgName.flatMap(LoginOperation::asProfileName);
        val orgId = orgClaim(accessToken.unsafeUnwrap());

        val matches = config.profiles().stream()
            .filter(p -> p.isSessionToken() && p.env().equals(env))
            .filter(p -> orgId.isPresent() && orgClaim(p.token().unsafeUnwrap()).equals(orgId))
            .map(Profile::nameOrDefault)
            .toList();

        val renamable = matches.stream().filter(name -> !name.isDefault()).toList();

        final Optional<ProfileName> existing;
        if (renamable.size() > 1) {
            existing = renamable.stream().filter(name -> config.profilesSharingLogin(name).contains(ProfileName.DEFAULT)).findFirst()
                .or(() -> renamable.stream().filter(name -> orgProfileName.equals(Optional.of(name))).findFirst());
        } else {
            existing = renamable.stream().findFirst().or(() -> matches.stream().findFirst());
        }

        val picked = existing
            .or(() -> orgProfileName.filter(name -> !config.profileExists(name)))
            .or(() -> Optional.of(ProfileName.DEFAULT).filter(name -> !config.profileExists(name)));

        picked.ifPresent(config::lookupProfile); // refuses a duplicated name, which saving would otherwise remove every copy of
        return picked;
    }

    /** The org's name as a profile name, if it can be one. */
    private static Optional<ProfileName> asProfileName(String orgName) {
        return ProfileName.parse(orgName).fold(_ -> Optional.<ProfileName>empty(), Optional::of)
            .filter(name -> !name.unwrap().matches("(?s).*[\\[\\]\\r\\n].*"));
    }

    /** The {@code org} claim of a session token. Reads expired tokens too; empty when the token is not a readable JWT. */
    private static Optional<String> orgClaim(String jwt) {
        try {
            val parts = jwt.split("\\.");
            return parts.length < 2
                ? Optional.empty()
                : nonBlank(JsonUtils.objectMapper().readTree(Base64.getUrlDecoder().decode(parts[1])).path("org").asText(""));
        } catch (IOException | IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    private Optional<LoginError> astraCsProfileError(AstraConfig config) {
        val profileName = request.profileName();

        if (profileName.flatMap(config::lookupProfile).filter(p -> !p.isSessionToken()).isPresent()) {
            return Optional.of(new LoginError("Profile '" + profileName.get().unwrap() + "' holds an AstraCS token (ASTRA_DB_APPLICATION_TOKEN), which login does not overwrite. "
                + "Pass a different profile name to log in under it."));
        }

        if (request.setAsDefault() && !profileName.map(ProfileName::isDefault).orElse(false)) {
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
        val tokenToRevoke = exchange.refreshToken().unsafeUnwrap();

        if (discovery.revocationEndpoint() == null) {
            ctx.log().warn("The login profile could not be saved, and the login server does not advertise a revocation endpoint, so the token it issued stays valid until it expires.");
            return;
        }
        try {
            webLoginGateway.revoke(discovery.revocationEndpoint(), tokenToRevoke, CLIENT_ID);
        } catch (Exception revokeEx) {
            ctx.log().warn("The login profile could not be saved, and the login server could not revoke the token it issued, so it stays valid until it expires.");
            ctx.log().exception("Login: revoke after failed save", revokeEx);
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
        // the issuer is always a host-only origin (see issuerFor), so RFC 8414 puts the metadata at this address
        val url = issuer + METADATA_PATH;
        val httpReq = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(15))
            .header("Accept", "application/json")
            .GET()
            .build();

        final HttpResponse<String> httpResp;
        try {
            httpResp = httpClient.send(httpReq, HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new IOException("could not reach " + url + " (" + e.getMessage() + ")");
        }

        if (httpResp.statusCode() != 200) {
            throw new IOException("no authorization server metadata at " + url + " (HTTP " + httpResp.statusCode() + ")");
        }
        return parseDiscovery(url, issuer, httpResp.body());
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

    // -----------------------------------------------------------------------------------------
    // Back-channel token exchange
    // -----------------------------------------------------------------------------------------

    /** On success {@code accessToken}, {@code refreshToken} and {@code expiresIn} are set and {@code error} is null; on failure only {@code error} is set. {@code scope} is the token response's, when it has one. */
    private record ExchangeOutcome(SessionToken accessToken, RefreshToken refreshToken, long expiresIn, String scope, Optional<String> orgName, String error) {
        static ExchangeOutcome ok(SessionToken accessToken, RefreshToken refreshToken, long expiresIn, String scope, Optional<String> orgName) { return new ExchangeOutcome(accessToken, refreshToken, expiresIn, scope, orgName, null); }
        static ExchangeOutcome failure(String error) { return new ExchangeOutcome(null, null, 0, null, Optional.empty(), error); }
    }

    private ExchangeOutcome doExchange(String tokenEndpoint, String code, String codeVerifier, String redirectUri, List<String> resources) {
        val form = new ArrayList<Map.Entry<String, String>>(List.of(
            Map.entry("grant_type", "authorization_code"),
            Map.entry("code", code),
            Map.entry("code_verifier", codeVerifier),
            Map.entry("client_id", CLIENT_ID),
            Map.entry("redirect_uri", redirectUri)
        ));
        resources.forEach(r -> form.add(Map.entry("resource", r)));

        ctx.log().debug("Login: POST ", tokenEndpoint, " grant_type=authorization_code resource=", resources.isEmpty() ? "<none>" : String.join(" ", resources));
        try {
            val httpResp = HttpUtils.POST_FORM(tokenEndpoint, form, c -> c, r -> r.header("Accept", "application/json"));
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

            // The login server always issues both; without them the profile could not be renewed, so treat the response as invalid.
            val refreshToken = body.path("refresh_token").asText("");
            if (refreshToken.isBlank()) {
                return ExchangeOutcome.failure("Token exchange succeeded but the response had no refresh_token.");
            }
            if (!body.path("expires_in").isNumber()) {
                return ExchangeOutcome.failure("Token exchange succeeded but the response had no expires_in.");
            }
            val expiresIn = body.path("expires_in").asLong();

            ctx.log().debug("Login: token response scope=", body.path("scope").asText("<not reported>"),
                " expires_in=", String.valueOf(expiresIn), " refresh_token=present");
            logTokenClaims(accessToken);

            // sec-eng is adding org_name to the token response; it is absent until that ships
            val orgName = nonBlank(body.path("org_name").asText(""));
            return ExchangeOutcome.ok(SessionToken.mkUnsafe(accessToken), RefreshToken.mkUnsafe(refreshToken), expiresIn, nonBlank(body.path("scope").asText("")).orElse(null), orgName);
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
            ctx.log().exception("Login: could not decode the access token claims", e);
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

    /** The database an endpoint URL points at. Only an https URL that is exactly the database's own apps origin is accepted, so a resource can't point at an arbitrary host. */
    private static AstraApiEndpoint parseDatabaseEndpoint(String endpoint) {
        try {
            val uri = URI.create(endpoint.trim());
            val parsed = DbRef.parseEndpoint(endpoint.trim());

            if ("https".equalsIgnoreCase(uri.getScheme()) && uri.getUserInfo() == null && uri.getPort() == -1
                && databaseUrl(parsed).equals("https://" + uri.getHost().toLowerCase(Locale.ROOT))) {
                return parsed;
            }
        } catch (RuntimeException ignored) {
            // not a database endpoint; reported below
        }
        throw new IllegalArgumentException("Not a valid Astra database endpoint: '" + endpoint + "'; expected https://<db-id>-<region>.apps.<astra domain>.");
    }

    /** The database URL, with no path. */
    private static String databaseUrl(AstraApiEndpoint endpoint) {
        return ApiLocator.getApiEndpoint(endpoint.getEnv(), endpoint.getDatabaseId().toString(), endpoint.getDatabaseRegion());
    }

    /** {@code --env}, else the environment all endpoints belong to, else PROD. */
    private AstraEnvironment resolveEnvironment(List<AstraApiEndpoint> endpoints) {
        val envs = endpoints.stream().map(AstraApiEndpoint::getEnv).distinct().toList();
        if (envs.size() > 1) {
            throw new IllegalArgumentException("The requested databases belong to different Astra environments (" + envs.stream().map(AstraEnvironment::name).collect(Collectors.joining(", ")) + "); log in once per environment.");
        }
        if (request.env().isPresent() && !envs.isEmpty() && !envs.getFirst().equals(request.env().get())) {
            throw new IllegalArgumentException("The requested databases belong to the " + envs.getFirst() + " environment, not " + request.env().get() + " (--env).");
        }
        return request.env().or(() -> envs.stream().findFirst()).orElse(AstraEnvironment.PROD);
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
}
