package com.dtsx.astra.cli.utils;

import com.dtsx.astra.cli.core.CliContext;
import com.dtsx.astra.cli.core.exceptions.AstraCliException;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.val;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static com.dtsx.astra.cli.core.output.ExitCode.IO_ISSUE;

/**
 * Talks to the token and revocation endpoints of the authorization server, so renewal and logout share one place
 * that sends the form requests and turns OAuth errors into messages the user can act on.
 * The endpoint URLs come from the server metadata saved with the profile; nothing is hardcoded.
 */
public class WebLoginClient {

    /** The server answered {@code invalid_grant}: the refresh token is expired or revoked, and retrying cannot help. */
    public static class InvalidGrantException extends AstraCliException {
        public InvalidGrantException(String message) {
            super(IO_ISSUE, message);
        }
    }

    /** A failure that may go away on its own, such as a network error or a 5xx answer, so the caller can try again. */
    private static class TransientFailureException extends AstraCliException {
        TransientFailureException(String message) {
            super(IO_ISSUE, message);
        }
    }

    /** How long to wait before each retry of a revoke, so a short outage does not leave the login active on the server. */
    private static final List<Duration> REVOKE_RETRY_DELAYS = List.of(Duration.ofMillis(500), Duration.ofMillis(1500));

    /** Result of a refresh. {@code expiresIn} is null when the server sent none, and {@code refreshToken} is null if it sent none. */
    public record AccessToken(String token, @Nullable Long expiresIn, @Nullable String refreshToken) {
        @Override
        public String toString() {
            return "AccessToken[expiresIn=" + expiresIn + "]"; // never print the tokens
        }
    }

    private final CliContext ctx;
    private final @Nullable String tokenUrl;
    private final @Nullable String revokeUrl;
    private final HttpClient client;
    private final List<Duration> revokeRetryDelays;

    /** Both URLs come from the authorization server's metadata. Each is null when it was not recorded or advertised. */
    public WebLoginClient(CliContext ctx, @Nullable String tokenUrl, @Nullable String revokeUrl) {
        this(ctx, tokenUrl, revokeUrl, REVOKE_RETRY_DELAYS);
    }

    public WebLoginClient(CliContext ctx, @Nullable String tokenUrl, @Nullable String revokeUrl, List<Duration> revokeRetryDelays) {
        this.ctx = ctx;
        this.tokenUrl = tokenUrl;
        this.revokeUrl = revokeUrl;
        this.revokeRetryDelays = revokeRetryDelays;
        this.client = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(20))
            .build();
    }

    /**
     * Renews a login: trades a refresh token for a new access token. The refresh token may be rotated, so callers must save
     * {@link AccessToken#refreshToken()} when it is not null.
     *
     * @throws InvalidGrantException when the login expired or was revoked
     * @throws AstraCliException on any other failure
     */
    public AccessToken refresh(String refreshToken, String clientId) {
        if (tokenUrl == null) {
            throw fail("No token endpoint is stored for this login.");
        }

        return toAccessToken(postForm(tokenUrl, Map.of(
            "grant_type", "refresh_token",
            "refresh_token", refreshToken,
            "client_id", clientId
        )));
    }

    private static AccessToken toAccessToken(JsonNode json) {
        val token = text(json, "access_token");
        if (token == null) {
            throw fail("The server did not return an access token.");
        }

        val expiresIn = json.path("expires_in");
        return new AccessToken(token, expiresIn.isNumber() && expiresIn.asLong() > 0 ? expiresIn.asLong() : null, text(json, "refresh_token"));
    }

    /**
     * Logs out on the server: revokes a refresh token (and with it the whole login) so it can no longer be used.
     *
     * A network error, HTTP 429 or a 5xx answer is retried after a short wait; any other failure is not.
     *
     * @throws AstraCliException if the server advertises no revocation endpoint or does not answer with HTTP 200
     */
    public void revoke(String token, String clientId) {
        if (revokeUrl == null) {
            throw fail("The login server does not advertise a revocation endpoint.");
        }

        for (var retry = 0; ; retry++) {
            try {
                revokeOnce(token, clientId);
                return;
            } catch (TransientFailureException e) {
                if (retry >= revokeRetryDelays.size()) {
                    throw e;
                }

                ctx.log().debug("WebLoginClient: revoke failed (", e.getMessage(), "), retrying");

                try {
                    Thread.sleep(revokeRetryDelays.get(retry));
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }

    private void revokeOnce(String token, String clientId) {
        val response = send(revokeUrl, Map.of("token", token, "client_id", clientId));
        val status = response.statusCode();

        if (status == 200) {
            return;
        }

        val message = "The login server could not revoke the login (HTTP " + status + ").";
        throw (status == 429 || status >= 500) ? new TransientFailureException(markup(message)) : fail(message);
    }

    private JsonNode postForm(String url, Map<String, String> form) {
        val response = send(url, form);

        JsonNode json;
        try {
            json = JsonUtils.readTree(response.body());
        } catch (Exception e) {
            ctx.log().debug("WebLoginClient: failed to parse response body (HTTP ", String.valueOf(response.statusCode()), ")");
            throw fail("The login server returned an unreadable response (HTTP " + response.statusCode() + ").");
        }

        if (response.statusCode() != 200) {
            val error = text(json, "error");
            val description = text(json, "error_description");
            ctx.log().debug("WebLoginClient: token request failed, error=", plain(String.valueOf(error)), " description=", plain(String.valueOf(description)));

            val message = oauthErrorMessage(error, description);
            throw "invalid_grant".equals(error) ? new InvalidGrantException(markup(message)) : fail(message);
        }
        return json;
    }

    /** The server's {@code error} and {@code error_description} are untrusted text, so they are made safe for markup here. */
    static String oauthErrorMessage(String error, String description) {
        if (error == null) {
            return "Login failed.";
        }
        val base = switch (error) {
            case "invalid_grant"  -> "Your login has expired or was revoked. Run 'astra config login' to log in again.";
            case "invalid_client" -> "Login failed: the client is not recognized or the redirect address is not allowed.";
            case "invalid_scope"  -> "Login failed: the requested scope is not allowed.";
            case "invalid_target" -> "Login failed: the requested resource is not allowed.";
            default               -> "Login failed: " + plain(error) + ".";
        };
        return (description != null) ? base + " (" + plain(description) + ")" : base;
    }

    /**
     * Makes text from the server inert in markup: control characters (such as ESC) become spaces, and every {@code @} is wrapped in
     * zero-width spaces so no {@code @|}, {@code |@}, {@code @'!} or {@code !@} sequence survives.
     */
    private static String plain(String serverText) {
        return serverText
            .replaceAll("\\p{Cntrl}", " ")
            .replace("$", "$\u200B")
            .replace("@", "\u200B@\u200B");
    }

    private HttpResponse<String> send(String url, Map<String, String> form) {
        val encoded = form.entrySet().stream()
            .map(e -> URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8) + "=" + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
            .collect(Collectors.joining("&"));

        ctx.log().debug("WebLoginClient: POST ", url);

        val request = HttpRequest.newBuilder()
            .uri(URI.create(url))
            .timeout(Duration.ofSeconds(20))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .header("Accept", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(encoded))
            .build();

        HttpResponse<String> response;
        try {
            response = client.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw fail("The login was interrupted.");
        } catch (IOException e) {
            ctx.log().debug("WebLoginClient: network error reaching ", url, ": ", e.getMessage());
            throw new TransientFailureException(markup("Could not reach the login server."));
        }

        ctx.log().debug("WebLoginClient: response HTTP ", String.valueOf(response.statusCode()));
        return response;
    }

    private static String text(JsonNode node, String field) {
        val value = node.path(field);
        return (value.isTextual() && !value.asText().isBlank()) ? value.asText() : null;
    }

    private static String markup(String message) {
        return "@|bold,red Error: " + message + "|@";
    }

    private static AstraCliException fail(String message) {
        return new AstraCliException(IO_ISSUE, markup(message));
    }
}
