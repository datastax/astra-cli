package com.dtsx.astra.cli.utils;

import com.dtsx.astra.cli.core.CliContext;
import com.dtsx.astra.cli.core.exceptions.AstraCliException;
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
import java.util.Map;
import java.util.stream.Collectors;

import static com.dtsx.astra.cli.core.output.ExitCode.IO_ISSUE;

/**
 * Talks to the revocation endpoint of the authorization server.
 * The URL comes from the server metadata; nothing is hardcoded.
 */
public class WebLoginClient {

    private final CliContext ctx;
    private final @Nullable String revokeUrl;
    private final HttpClient client;

    /** {@code revokeUrl} comes from the authorization server's metadata and is null when it does not advertise a revocation endpoint. */
    public WebLoginClient(CliContext ctx, @Nullable String revokeUrl) {
        this.ctx = ctx;
        this.revokeUrl = revokeUrl;
        this.client = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(20))
            .build();
    }

    /**
     * Revokes a token on the server so it can no longer be used.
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
            throw fail("Could not reach the login server.");
        }

        ctx.log().debug("WebLoginClient: response HTTP ", String.valueOf(response.statusCode()));
        return response;
    }

    private static AstraCliException fail(String message) {
        return new AstraCliException(IO_ISSUE, "@|bold,red Error: " + message + "|@");
    }
}
