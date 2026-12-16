package com.dtsx.astra.cli.utils;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.stream.Collectors;

import com.dtsx.astra.cli.core.exceptions.AstraCliException;
import static com.dtsx.astra.cli.core.output.ExitCode.IO_ISSUE;
import com.fasterxml.jackson.databind.JsonNode;

import lombok.extern.slf4j.Slf4j;
import lombok.val;
import org.jetbrains.annotations.Nullable;

/**
 * Talks to the token and revocation endpoints of the authorization server, so renewal and logout share one place
 * that sends the form requests and turns OAuth errors into messages the user can act on.
 * The endpoint URLs come from the server metadata saved with the profile; nothing is hardcoded.
 */
@Slf4j
public class WebLoginClient {

    /** Substring present in the exception message when the server returns {@code invalid_grant}, used by the refresher to detect permanent failures. */
    public static final String INVALID_GRANT_MARKER = "expired or was revoked";

    /** Result of the token call ({@code authorization_code} grant). {@code refreshToken} is null if the server sent none. */
    public record AccessToken(String token, long expiresIn, String refreshToken) {
        @Override
        public String toString() {
            return "AccessToken[expiresIn=" + expiresIn + "]"; // never print the tokens
        }
    }

    private final String tokenUrl;
    private final @Nullable String revokeUrl;
    private final HttpClient client;

    /** Both URLs come from the authorization server's metadata. {@code revokeUrl} is null when it does not advertise a revocation endpoint. */
    public WebLoginClient(String tokenUrl, @Nullable String revokeUrl) {
        this.tokenUrl = tokenUrl;
        this.revokeUrl = revokeUrl;
        this.client = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(20))
            .build();
    }

    /**
     * Trades the code from the browser redirect (plus the PKCE verifier) for an access token. Only tests call this today:
     * {@link com.dtsx.astra.cli.operations.LoginOperation} does its own exchange because it also sends the {@code resource}, which this method does not.
     *
     * @param code         authorization code from the loopback redirect
     * @param codeVerifier raw PKCE verifier generated at login start
     * @param clientId     OAuth client ID
     * @param redirectUri  loopback redirect URI
     * @return access token, expiry lifetime in seconds, and refresh token if issued
     */
    public AccessToken exchangeCodeForToken(String code, String codeVerifier, String clientId, String redirectUri) {
        val body = Map.of(
            "grant_type", "authorization_code",
            "code", code,
            "code_verifier", codeVerifier,
            "client_id", clientId,
            "redirect_uri", redirectUri
        );

        return toAccessToken(postForm(body));
    }

    /**
     * Renews a login: trades a refresh token for a new access token. The refresh token may be rotated, so callers must save
     * {@link AccessToken#refreshToken()} when it is not null.
     *
     * @throws AstraCliException with {@link #INVALID_GRANT_MARKER} in the message when the login expired or was revoked
     */
    public AccessToken refresh(String refreshToken, String clientId) {
        return toAccessToken(postForm(Map.of(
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
        return new AccessToken(token, json.path("expires_in").asLong(0), text(json, "refresh_token"));
    }

    /**
     * Logs out on the server: revokes a refresh token (and with it the whole login) so it can no longer be used.
     *
     * @throws AstraCliException if the server advertises no revocation endpoint or does not answer with HTTP 200
     */
    public void revoke(String token, String clientId) {
        if (revokeUrl == null) {
            throw fail("The login server does not advertise a revocation endpoint.");
        }

        val response = send(revokeUrl, Map.of("token", token, "client_id", clientId));

        if (response.statusCode() != 200) {
            throw fail("The login server could not revoke the login (HTTP " + response.statusCode() + ").");
        }
    }

    private JsonNode postForm(Map<String, String> form) {
        val response = send(tokenUrl, form);

        JsonNode json;
        try {
            json = JsonUtils.readTree(response.body());
        } catch (Exception e) {
            log.debug("WebLoginClient: failed to parse response body (HTTP {})", response.statusCode());
            throw fail("The login server returned an unreadable response (HTTP " + response.statusCode() + ").");
        }

        if (response.statusCode() != 200) {
            val error = text(json, "error");
            val description = text(json, "error_description");
            log.debug("WebLoginClient: token request failed — error={} description={}", error, description);
            throw fail(oauthErrorMessage(error, description));
        }
        return json;
    }

    static String oauthErrorMessage(String error, String description) {
        if (error == null) {
            return "Login failed.";
        }
        val base = switch (error) {
            case "invalid_grant"  -> "Your login has expired or was revoked. Run 'astra login' to log in again.";
            case "invalid_client" -> "Login failed: the client is not recognized or the redirect address is not allowed.";
            case "invalid_scope"  -> "Login failed: the requested scope is not allowed.";
            case "invalid_target" -> "Login failed: the requested resource is not allowed.";
            default               -> "Login failed: " + error + ".";
        };
        return (description != null) ? base + " (" + description + ")" : base;
    }

    private HttpResponse<String> send(String url, Map<String, String> form) {
        val encoded = form.entrySet().stream()
            .map(e -> URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8) + "=" + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
            .collect(Collectors.joining("&"));

        log.debug("WebLoginClient: POST {} grant_type={}", url, form.getOrDefault("grant_type", "n/a"));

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
            log.debug("WebLoginClient: network error reaching {}: {}", url, e.getMessage());
            throw fail("Could not reach the login server.");
        }

        log.debug("WebLoginClient: response HTTP {}", response.statusCode());
        return response;
    }

    private static String text(JsonNode node, String field) {
        val value = node.path(field);
        return (value.isTextual() && !value.asText().isBlank()) ? value.asText() : null;
    }

    private static AstraCliException fail(String message) {
        return new AstraCliException(IO_ISSUE, "@|bold,red Error: " + message + "|@");
    }
}
