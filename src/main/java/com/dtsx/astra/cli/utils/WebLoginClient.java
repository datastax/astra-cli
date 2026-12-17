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

import lombok.extern.slf4j.Slf4j;
import lombok.val;
import org.jetbrains.annotations.Nullable;

/**
 * Talks to the token and revocation endpoints of the authorization server, so logout has one place
 * that sends the form requests and turns OAuth errors into messages the user can act on.
 * The endpoint URLs come from the server metadata saved with the profile; nothing is hardcoded.
 */
@Slf4j
public class WebLoginClient {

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

    private static AstraCliException fail(String message) {
        return new AstraCliException(IO_ISSUE, "@|bold,red Error: " + message + "|@");
    }
}
