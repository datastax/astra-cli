package com.dtsx.astra.cli.unit.utils;

import com.dtsx.astra.cli.core.exceptions.AstraCliException;
import com.dtsx.astra.cli.testlib.extensions.context.TestCliContext;
import com.dtsx.astra.cli.testlib.extensions.context.UseTestCtx;
import com.dtsx.astra.cli.utils.WebLoginClient;
import com.sun.net.httpserver.HttpServer;
import lombok.val;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class WebLoginClientTest {
    private HttpServer server;
    private WebLoginClient client;

    @UseTestCtx(fs = "jimfs")
    private TestCliContext ctx;

    private final List<Map<String, String>> requests = new ArrayList<>();
    private int status = 200;
    private int revokeFailures = Integer.MAX_VALUE; // the revoke endpoint answers with `status` for this many requests, then 200
    private String base;
    private String responseBody = "{}";

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v2/oauth/token", exchange -> {
            val body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            requests.add(parseForm(body));
            val bytes = responseBody.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.getResponseBody().close();
        });
        server.createContext("/v2/oauth/revoke", exchange -> {
            requests.add(parseForm(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            exchange.sendResponseHeaders(requests.size() <= revokeFailures ? status : 200, -1);
            exchange.close();
        });
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
        client = new WebLoginClient(ctx.get(), base + "/v2/oauth/token", base + "/v2/oauth/revoke");
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private static Map<String, String> parseForm(String body) {
        val out = new HashMap<String, String>();
        for (val pair : body.split("&")) {
            val kv = pair.split("=", 2);
            out.put(URLDecoder.decode(kv[0], StandardCharsets.UTF_8), URLDecoder.decode(kv[1], StandardCharsets.UTF_8));
        }
        return out;
    }

    @Test
    void refresh_sends_the_refresh_grant_and_returns_the_rotated_refresh_token() {
        responseBody = "{\"access_token\":\"new-jwt\",\"expires_in\":900,\"refresh_token\":\"new-refresh\"}";

        val token = client.refresh("old-refresh", "astra-cli");

        assertThat(requests).singleElement().isEqualTo(Map.of(
            "grant_type", "refresh_token",
            "refresh_token", "old-refresh",
            "client_id", "astra-cli"
        ));
        assertThat(token.token()).isEqualTo("new-jwt");
        assertThat(token.expiresIn()).isEqualTo(900L);
        assertThat(token.refreshToken()).isEqualTo("new-refresh");
    }

    @Test
    void refresh_rejection_is_reported_without_echoing_the_refresh_token() {
        status = 400;
        responseBody = "{\"error\":\"invalid_grant\"}";

        assertThatThrownBy(() -> client.refresh("old-refresh", "astra-cli"))
            .isInstanceOf(WebLoginClient.InvalidGrantException.class)
            .hasMessageContaining("expired or was revoked")
            .hasMessageContaining("astra config login")
            .hasMessageNotContaining("old-refresh");
    }

    @Test
    void invalid_client_produces_a_readable_message() {
        status = 401;
        responseBody = "{\"error\":\"invalid_client\"}";

        assertThatThrownBy(() -> client.refresh("r", "astra-cli"))
            .isInstanceOf(AstraCliException.class)
            .hasMessageContaining("not recognized")
            .hasMessageNotContaining("invalid_client");
    }

    @Test
    void invalid_scope_produces_a_readable_message() {
        status = 400;
        responseBody = "{\"error\":\"invalid_scope\"}";

        assertThatThrownBy(() -> client.refresh("r", "astra-cli"))
            .isInstanceOf(AstraCliException.class)
            .hasMessageContaining("scope is not allowed")
            .hasMessageNotContaining("invalid_scope");
    }

    @Test
    void invalid_target_produces_a_readable_message() {
        status = 400;
        responseBody = "{\"error\":\"invalid_target\"}";

        assertThatThrownBy(() -> client.refresh("r", "astra-cli"))
            .isInstanceOf(AstraCliException.class)
            .hasMessageContaining("resource is not allowed")
            .hasMessageNotContaining("invalid_target");
    }

    @Test
    void error_description_is_appended_when_present() {
        status = 400;
        responseBody = "{\"error\":\"invalid_scope\",\"error_description\":\"astra:db:write not granted\"}";

        assertThatThrownBy(() -> client.refresh("r", "astra-cli"))
            .isInstanceOf(AstraCliException.class)
            .hasMessageContaining("astra:db:write not granted");
    }

    @Test
    void revoke_sends_the_token_and_client_id_and_accepts_an_empty_200() {
        client.revoke("the-refresh-token", "astra-cli");

        assertThat(requests).singleElement().isEqualTo(Map.of("token", "the-refresh-token", "client_id", "astra-cli"));
    }

    @Test
    void revoke_failure_is_reported_without_echoing_the_token() {
        status = 500;

        assertThatThrownBy(() -> client.revoke("the-refresh-token", "astra-cli"))
            .isInstanceOf(AstraCliException.class)
            .hasMessageContaining("HTTP 500")
            .hasMessageNotContaining("the-refresh-token");
    }

    @Test
    void revoke_retries_a_server_error_and_stops_once_it_succeeds() {
        client = new WebLoginClient(ctx.get(), base + "/v2/oauth/token", base + "/v2/oauth/revoke", List.of(Duration.ZERO, Duration.ZERO));
        status = 503;
        revokeFailures = 2;

        client.revoke("the-refresh-token", "astra-cli");

        assertThat(requests).hasSize(3);
    }

    @Test
    void revoke_gives_up_after_the_last_retry() {
        client = new WebLoginClient(ctx.get(), base + "/v2/oauth/token", base + "/v2/oauth/revoke", List.of(Duration.ZERO, Duration.ZERO));
        status = 500;

        assertThatThrownBy(() -> client.revoke("the-refresh-token", "astra-cli"))
            .hasMessageContaining("HTTP 500");

        assertThat(requests).hasSize(3);
    }

    @Test
    void revoke_does_not_retry_a_rejected_request() {
        client = new WebLoginClient(ctx.get(), base + "/v2/oauth/token", base + "/v2/oauth/revoke", List.of(Duration.ZERO, Duration.ZERO));
        status = 400;

        assertThatThrownBy(() -> client.revoke("the-refresh-token", "astra-cli"))
            .hasMessageContaining("HTTP 400");

        assertThat(requests).hasSize(1);
    }

    @Test
    void discovered_token_and_revoke_endpoints_are_used_instead_of_the_default_paths() {
        server.createContext("/custom/token", exchange -> {
            requests.add(parseForm(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            val bytes = "{\"access_token\":\"jwt-value\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.getResponseBody().close();
        });
        server.createContext("/custom/revoke", exchange -> {
            requests.add(parseForm(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        val base = "http://127.0.0.1:" + server.getAddress().getPort();
        val custom = new WebLoginClient(ctx.get(), base + "/custom/token", base + "/custom/revoke");

        assertThat(custom.refresh("old-refresh", "astra-cli").token()).isEqualTo("jwt-value");
        custom.revoke("the-refresh-token", "astra-cli");

        assertThat(requests).hasSize(2);
        assertThat(requests.get(1)).containsEntry("token", "the-refresh-token");
    }

    @Test
    void revoke_without_a_revocation_endpoint_is_reported_without_sending_anything() {
        val base = "http://127.0.0.1:" + server.getAddress().getPort();
        val noRevoke = new WebLoginClient(ctx.get(), null, null);

        assertThatThrownBy(() -> noRevoke.revoke("the-refresh-token", "astra-cli"))
            .isInstanceOf(AstraCliException.class)
            .hasMessageContaining("does not advertise a revocation endpoint")
            .hasMessageNotContaining("the-refresh-token");
        assertThat(requests).isEmpty();
    }

    @Test
    void refresh_throws_when_access_token_missing_from_200() {
        responseBody = "{\"token_type\":\"Bearer\"}";

        assertThatThrownBy(() -> client.refresh("r", "astra-cli"))
            .isInstanceOf(AstraCliException.class);
    }

    @Test
    void refresh_surfaces_oauth_error_without_dumping_the_body() {
        status = 400;
        responseBody = "{\"error\":\"invalid_grant\",\"error_description\":\"Authorization code is invalid\",\"secret\":\"do-not-print\"}";

        assertThatThrownBy(() -> client.refresh("r", "astra-cli"))
            .isInstanceOf(AstraCliException.class)
            .hasMessageContaining("expired or was revoked")
            .hasMessageContaining("Authorization code is invalid")
            .hasMessageNotContaining("do-not-print");
    }

    @Test
    void a_missing_expires_in_is_reported_as_absent() {
        responseBody = "{\"access_token\":\"new-jwt\"}";

        assertThat(client.refresh("old-refresh", "astra-cli").expiresIn()).isNull();
    }

    @Test
    void server_text_cannot_inject_markup() {
        status = 400;
        responseBody = "{\"error\":\"x\",\"error_description\":\"|@ @|red boom|@ @'!x!@ ${cli.name} \\u001b[31m\"}";

        assertThatThrownBy(() -> client.refresh("r", "astra-cli"))
            .isInstanceOf(AstraCliException.class)
            .satisfies(e -> assertThat(e.getMessage())
                .doesNotContain("@|red")
                .doesNotContain("|@ ")
                .doesNotContain("@'!")
                .doesNotContain("!@")
                .doesNotContain("${")
                .doesNotContain("\u001b"));
    }

    @Test
    void refresh_failure_does_not_echo_the_token_field() {
        status = 500;
        responseBody = "{\"error\":\"server_error\",\"access_token\":\"leak\"}";

        assertThatThrownBy(() -> client.refresh("r", "astra-cli"))
            .isInstanceOf(AstraCliException.class)
            .hasMessageContaining("server_error")
            .hasMessageNotContaining("leak");
    }

    @Test
    void unreadable_response_is_reported_as_an_error() {
        responseBody = "<html>not json</html>";

        assertThatThrownBy(() -> client.refresh("r", "astra-cli"))
            .isInstanceOf(AstraCliException.class);
    }

    @Test
    void an_unreachable_token_endpoint_is_reported_without_echoing_the_refresh_token() throws IOException {
        int closedPort;
        try (val socket = new ServerSocket(0, 0, InetAddress.getLoopbackAddress())) {
            closedPort = socket.getLocalPort();
        }
        val unreachable = new WebLoginClient(ctx.get(), "http://127.0.0.1:" + closedPort + "/v2/oauth/token", null);

        assertThatThrownBy(() -> unreachable.refresh("old-refresh", "astra-cli"))
            .isInstanceOf(AstraCliException.class)
            .isNotInstanceOf(WebLoginClient.InvalidGrantException.class)
            .hasMessageContaining("Could not reach the login server")
            .hasMessageNotContaining("old-refresh");
    }

    @Test
    void a_gateway_error_page_is_not_mistaken_for_a_rejected_refresh_token() {
        status = 502;
        responseBody = "<html>Bad Gateway</html>";

        assertThatThrownBy(() -> client.refresh("r", "astra-cli"))
            .isInstanceOf(AstraCliException.class)
            .isNotInstanceOf(WebLoginClient.InvalidGrantException.class)
            .hasMessageContaining("HTTP 502");
    }
}
