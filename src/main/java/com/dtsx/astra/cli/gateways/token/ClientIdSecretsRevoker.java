package com.dtsx.astra.cli.gateways.token;

import com.dtsx.astra.cli.core.exceptions.AstraCliException;
import com.dtsx.astra.sdk.utils.AstraEnvironment;
import lombok.val;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import static com.dtsx.astra.cli.core.output.ExitCode.IO_ISSUE;

/**
 * Destroys an AstraCS token through the DevOps API ({@code DELETE /v2/clientIdSecrets/{clientId}}, operation
 * {@code deleteTokenForClient}), authenticated with an access token. Nothing here ever includes a token in a message.
 */
public final class ClientIdSecretsRevoker {
    private ClientIdSecretsRevoker() {}

    /** @throws AstraCliException if the DevOps API is unreachable or does not answer 200 */
    public static void revoke(AstraEnvironment env, String accessToken, String clientId) {
        val base = env.getEndPoint().replaceAll("/+$", "");
        val encodedId = URLEncoder.encode(clientId, StandardCharsets.UTF_8).replace("+", "%20");

        val request = HttpRequest.newBuilder()
            .uri(URI.create(base + "/clientIdSecrets/" + encodedId))
            .timeout(Duration.ofSeconds(20))
            .header("Authorization", "Bearer " + accessToken)
            .header("Accept", "application/json")
            .DELETE()
            .build();

        val client = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

        final HttpResponse<Void> response;
        try {
            response = client.send(request, HttpResponse.BodyHandlers.discarding());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AstraCliException(IO_ISSUE, "The DevOps API call was interrupted.");
        } catch (IOException e) {
            throw new AstraCliException(IO_ISSUE, "Could not reach the DevOps API.");
        }

        if (response.statusCode() != 200) {
            throw new AstraCliException(IO_ISSUE, "The DevOps API could not destroy the AstraCS token (HTTP " + response.statusCode() + ").");
        }
    }
}
