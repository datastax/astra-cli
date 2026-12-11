package com.dtsx.astra.cli.unit.gateways.token;

import com.dtsx.astra.cli.gateways.token.ClientIdSecretsRevoker;
import com.dtsx.astra.sdk.utils.AstraEnvironment;
import com.sun.net.httpserver.HttpServer;
import lombok.val;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class ClientIdSecretsRevokerTest {
    private HttpServer server;
    private AstraEnvironment env;

    private final List<String> requests = new ArrayList<>();
    private final List<String> authorizations = new ArrayList<>();
    private int status = 200;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v2/clientIdSecrets", exchange -> {
            requests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getRawPath());
            authorizations.add(exchange.getRequestHeaders().getFirst("Authorization"));
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
        });
        server.start();
        env = AstraEnvironment.local("http://127.0.0.1:" + server.getAddress().getPort() + "/v2");
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void sends_a_single_delete_to_the_client_id_secrets_endpoint_of_the_environment_with_a_bearer_token() {
        ClientIdSecretsRevoker.revoke(env, "the-access-token", "client-123");

        assertThat(requests).containsExactly("DELETE /v2/clientIdSecrets/client-123");
        assertThat(authorizations).containsExactly("Bearer the-access-token");
    }

    @Test
    void percent_encodes_the_client_id() {
        ClientIdSecretsRevoker.revoke(env, "the-access-token", "a b/c");

        assertThat(requests).containsExactly("DELETE /v2/clientIdSecrets/a%20b%2Fc");
    }

    @Test
    void throws_when_the_devops_api_refuses() {
        for (val code : List.of(400, 401, 403, 500)) {
            status = code;

            assertThatThrownBy(() -> ClientIdSecretsRevoker.revoke(env, "the-access-token", "client-123"))
                .isInstanceOf(RuntimeException.class);
        }
    }

    @Test
    void uses_the_prod_dev_and_test_devops_urls_of_the_environment() {
        assertThat(AstraEnvironment.PROD.getEndPoint()).isEqualTo("https://api.astra.datastax.com/v2");
        assertThat(AstraEnvironment.DEV.getEndPoint()).isEqualTo("https://api.dev.cloud.datastax.com/v2");
        assertThat(AstraEnvironment.TEST.getEndPoint()).isEqualTo("https://api.test.cloud.datastax.com/v2");
    }
}
