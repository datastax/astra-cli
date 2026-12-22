package com.dtsx.astra.cli.gateways.weblogin;

import com.dtsx.astra.cli.core.CliContext;
import com.dtsx.astra.cli.core.exceptions.AstraCliException;
import com.dtsx.astra.cli.core.models.RefreshToken;
import com.dtsx.astra.cli.core.models.SessionToken;
import com.dtsx.astra.cli.utils.HttpUtils;
import com.dtsx.astra.cli.utils.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.RequiredArgsConstructor;
import lombok.val;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static com.dtsx.astra.cli.core.output.ExitCode.IO_ISSUE;

@RequiredArgsConstructor
public class WebLoginGatewayImpl implements WebLoginGateway {
    /** A failure that may go away on its own, such as a network error or a 5xx answer, so the caller can try again. */
    private static class TransientFailureException extends AstraCliException {
        TransientFailureException(String message) {
            super(IO_ISSUE, message);
        }
    }

    /** How long to wait before each retry of a revoke, so a short outage does not leave the login active on the server. */
    private static final List<Duration> REVOKE_RETRY_DELAYS = List.of(Duration.ofMillis(500), Duration.ofMillis(1500));

    private final CliContext ctx;
    private final List<Duration> revokeRetryDelays;

    public WebLoginGatewayImpl(CliContext ctx) {
        this(ctx, REVOKE_RETRY_DELAYS);
    }

    @Override
    public AccessToken refresh(String tokenUrl, RefreshToken refreshToken, String clientId) {
        val json = postForm(tokenUrl, List.of(
            Map.entry("grant_type", "refresh_token"),
            Map.entry("refresh_token", refreshToken.unsafeUnwrap()),
            Map.entry("client_id", clientId)
        ));

        val token = text(json, "access_token");
        if (token == null) {
            throw fail("The server did not return an access token.");
        }

        val expiresIn = json.path("expires_in");
        val newRefreshToken = text(json, "refresh_token");

        return new AccessToken(
            SessionToken.mkUnsafe(token), // a session token is a JWT, which AstraToken.parse rejects
            expiresIn.isNumber() && expiresIn.asLong() > 0 ? expiresIn.asLong() : null,
            newRefreshToken == null ? null : RefreshToken.mkUnsafe(newRefreshToken)
        );
    }

    @Override
    public void revoke(@Nullable String revokeUrl, String token, String clientId) {
        if (revokeUrl == null) {
            throw fail("The login server does not advertise a revocation endpoint.");
        }

        for (var retry = 0; ; retry++) {
            try {
                revokeOnce(revokeUrl, token, clientId);
                return;
            } catch (TransientFailureException e) {
                if (retry >= revokeRetryDelays.size()) {
                    throw e;
                }

                ctx.log().debug("WebLoginGateway: revoke failed (", e.getMessage(), "), retrying");

                try {
                    Thread.sleep(revokeRetryDelays.get(retry));
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }

    private void revokeOnce(String revokeUrl, String token, String clientId) {
        val response = send(revokeUrl, List.of(Map.entry("token", token), Map.entry("client_id", clientId)));
        val status = response.statusCode();

        if (status == 200) {
            return;
        }

        val message = "The login server could not revoke the login (HTTP " + status + ").";
        throw (status == 429 || status >= 500) ? new TransientFailureException(markup(message)) : fail(message);
    }

    private JsonNode postForm(String url, List<Map.Entry<String, String>> form) {
        val response = send(url, form);

        JsonNode json;
        try {
            json = JsonUtils.readTree(response.body());
        } catch (Exception e) {
            ctx.log().debug("WebLoginGateway: failed to parse response body (HTTP ", String.valueOf(response.statusCode()), ")");
            throw fail("The login server returned an unreadable response (HTTP " + response.statusCode() + ").");
        }

        if (response.statusCode() != 200) {
            val error = text(json, "error");
            val description = text(json, "error_description");
            ctx.log().debug("WebLoginGateway: token request failed, error=", plain(String.valueOf(error)), " description=", plain(String.valueOf(description)));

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

    private HttpResponse<String> send(String url, List<Map.Entry<String, String>> form) {
        ctx.log().debug("WebLoginGateway: POST ", url);

        HttpResponse<String> response;
        try {
            response = HttpUtils.POST_FORM(url, form, c -> c, r -> r.header("Accept", "application/json"));
        } catch (InterruptedException e) {
            throw fail("The login was interrupted.");
        } catch (IOException e) {
            ctx.log().exception("WebLoginGateway: network error reaching " + url, e);
            throw new TransientFailureException(markup("Could not reach the login server."));
        }

        ctx.log().debug("WebLoginGateway: response HTTP ", String.valueOf(response.statusCode()));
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
