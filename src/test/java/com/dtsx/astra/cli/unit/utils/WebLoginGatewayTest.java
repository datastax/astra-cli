package com.dtsx.astra.cli.unit.utils;

import com.dtsx.astra.cli.core.exceptions.AstraCliException;
import com.dtsx.astra.cli.core.models.RefreshToken;
import com.dtsx.astra.cli.gateways.weblogin.WebLoginGateway.InvalidGrantException;
import com.dtsx.astra.cli.testlib.extensions.context.TestCliContext;
import com.dtsx.astra.cli.testlib.extensions.context.UseTestCtx;
import com.dtsx.astra.cli.gateways.weblogin.WebLoginGatewayImpl;
import com.dtsx.astra.cli.utils.HttpUtils;
import com.sun.net.httpserver.HttpServer;
import lombok.val;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class WebLoginGatewayTest {
    private HttpServer server;
    private WebLoginGatewayImpl gateway;
    private String tokenUrl;
    private String revokeUrl;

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
            requests.add(HttpUtils.formDecode(body));
            val bytes = responseBody.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.getResponseBody().close();
        });
        server.createContext("/v2/oauth/revoke", exchange -> {
            requests.add(HttpUtils.formDecode(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            exchange.sendResponseHeaders(requests.size() <= revokeFailures ? status : 200, -1);
            exchange.close();
        });
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
        gateway = new WebLoginGatewayImpl(ctx.get(), List.of()); // no retry waits unless a test asks for them
        tokenUrl = base + "/v2/oauth/token";
        revokeUrl = base + "/v2/oauth/revoke";
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void refresh_sends_the_refresh_grant_and_returns_the_rotated_refresh_token() {
        responseBody = "{\"access_token\":\"new-jwt\",\"expires_in\":900,\"refresh_token\":\"new-refresh\"}";

        val token = gateway.refresh(tokenUrl, RefreshToken.mkUnsafe("old-refresh"), "astra-cli");

        assertThat(requests).singleElement().isEqualTo(Map.of(
            "grant_type", "refresh_token",
            "refresh_token", "old-refresh",
            "client_id", "astra-cli"
        ));
        assertThat(token.token().unsafeUnwrap()).isEqualTo("new-jwt");
        assertThat(token.expiresIn()).isEqualTo(900L);
        assertThat(token.refreshToken()).isEqualTo(RefreshToken.mkUnsafe("new-refresh"));
    }

    @Test
    void refresh_rejection_is_reported_without_echoing_the_refresh_token() {
        status = 400;
        responseBody = "{\"error\":\"invalid_grant\"}";

        assertThatThrownBy(() -> gateway.refresh(tokenUrl, RefreshToken.mkUnsafe("old-refresh"), "astra-cli"))
            .isInstanceOf(InvalidGrantException.class)
            .hasMessageContaining("expired or was revoked")
            .hasMessageContaining("astra config login")
            .hasMessageNotContaining("old-refresh");
    }

    @Test
    void invalid_client_produces_a_readable_message() {
        status = 401;
        responseBody = "{\"error\":\"invalid_client\"}";

        assertThatThrownBy(() -> gateway.refresh(tokenUrl, RefreshToken.mkUnsafe("r"), "astra-cli"))
            .isInstanceOf(AstraCliException.class)
            .hasMessageContaining("not recognized")
            .hasMessageNotContaining("invalid_client");
    }

    @Test
    void invalid_scope_produces_a_readable_message() {
        status = 400;
        responseBody = "{\"error\":\"invalid_scope\"}";

        assertThatThrownBy(() -> gateway.refresh(tokenUrl, RefreshToken.mkUnsafe("r"), "astra-cli"))
            .isInstanceOf(AstraCliException.class)
            .hasMessageContaining("scope is not allowed")
            .hasMessageNotContaining("invalid_scope");
    }

    @Test
    void invalid_target_produces_a_readable_message() {
        status = 400;
        responseBody = "{\"error\":\"invalid_target\"}";

        assertThatThrownBy(() -> gateway.refresh(tokenUrl, RefreshToken.mkUnsafe("r"), "astra-cli"))
            .isInstanceOf(AstraCliException.class)
            .hasMessageContaining("resource is not allowed")
            .hasMessageNotContaining("invalid_target");
    }

    @Test
    void error_description_is_appended_when_present() {
        status = 400;
        responseBody = "{\"error\":\"invalid_scope\",\"error_description\":\"astra:db:write not granted\"}";

        assertThatThrownBy(() -> gateway.refresh(tokenUrl, RefreshToken.mkUnsafe("r"), "astra-cli"))
            .isInstanceOf(AstraCliException.class)
            .hasMessageContaining("astra:db:write not granted");
    }

    @Test
    void revoke_sends_the_token_and_client_id_and_accepts_an_empty_200() {
        gateway.revoke(revokeUrl, "the-refresh-token", "astra-cli");

        assertThat(requests).singleElement().isEqualTo(Map.of("token", "the-refresh-token", "client_id", "astra-cli"));
    }

    @Test
    void revoke_failure_is_reported_without_echoing_the_token() {
        status = 500;

        assertThatThrownBy(() -> gateway.revoke(revokeUrl, "the-refresh-token", "astra-cli"))
            .isInstanceOf(AstraCliException.class)
            .hasMessageContaining("HTTP 500")
            .hasMessageNotContaining("the-refresh-token");
    }

    @Test
    void revoke_retries_a_server_error_and_stops_once_it_succeeds() {
        gateway = new WebLoginGatewayImpl(ctx.get(), List.of(Duration.ZERO, Duration.ZERO));
        status = 503;
        revokeFailures = 2;

        gateway.revoke(revokeUrl, "the-refresh-token", "astra-cli");

        assertThat(requests).hasSize(3);
    }

    @Test
    void revoke_gives_up_after_the_last_retry() {
        gateway = new WebLoginGatewayImpl(ctx.get(), List.of(Duration.ZERO, Duration.ZERO));
        status = 500;

        assertThatThrownBy(() -> gateway.revoke(revokeUrl, "the-refresh-token", "astra-cli"))
            .hasMessageContaining("HTTP 500");

        assertThat(requests).hasSize(3);
    }

    @Test
    void revoke_does_not_retry_a_rejected_request() {
        gateway = new WebLoginGatewayImpl(ctx.get(), List.of(Duration.ZERO, Duration.ZERO));
        status = 400;

        assertThatThrownBy(() -> gateway.revoke(revokeUrl, "the-refresh-token", "astra-cli"))
            .hasMessageContaining("HTTP 400");

        assertThat(requests).hasSize(1);
    }

    @Test
    void discovered_token_and_revoke_endpoints_are_used_instead_of_the_default_paths() {
        server.createContext("/custom/token", exchange -> {
            requests.add(HttpUtils.formDecode(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            val bytes = "{\"access_token\":\"jwt-value\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.getResponseBody().close();
        });
        server.createContext("/custom/revoke", exchange -> {
            requests.add(HttpUtils.formDecode(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        val base = "http://127.0.0.1:" + server.getAddress().getPort();
        assertThat(gateway.refresh(base + "/custom/token", RefreshToken.mkUnsafe("old-refresh"), "astra-cli").token().unsafeUnwrap()).isEqualTo("jwt-value");
        gateway.revoke(base + "/custom/revoke", "the-refresh-token", "astra-cli");

        assertThat(requests).hasSize(2);
        assertThat(requests.get(1)).containsEntry("token", "the-refresh-token");
    }

    @Test
    void revoke_without_a_revocation_endpoint_is_reported_without_sending_anything() {
        assertThatThrownBy(() -> gateway.revoke(null, "the-refresh-token", "astra-cli"))
            .isInstanceOf(AstraCliException.class)
            .hasMessageContaining("does not advertise a revocation endpoint")
            .hasMessageNotContaining("the-refresh-token");
        assertThat(requests).isEmpty();
    }

    @Test
    void refresh_throws_when_access_token_missing_from_200() {
        responseBody = "{\"token_type\":\"Bearer\"}";

        assertThatThrownBy(() -> gateway.refresh(tokenUrl, RefreshToken.mkUnsafe("r"), "astra-cli"))
            .isInstanceOf(AstraCliException.class);
    }

    @Test
    void refresh_surfaces_oauth_error_without_dumping_the_body() {
        status = 400;
        responseBody = "{\"error\":\"invalid_grant\",\"error_description\":\"Authorization code is invalid\",\"secret\":\"do-not-print\"}";

        assertThatThrownBy(() -> gateway.refresh(tokenUrl, RefreshToken.mkUnsafe("r"), "astra-cli"))
            .isInstanceOf(AstraCliException.class)
            .hasMessageContaining("expired or was revoked")
            .hasMessageContaining("Authorization code is invalid")
            .hasMessageNotContaining("do-not-print");
    }

    @Test
    void a_missing_expires_in_is_reported_as_absent() {
        responseBody = "{\"access_token\":\"new-jwt\"}";

        assertThat(gateway.refresh(tokenUrl, RefreshToken.mkUnsafe("old-refresh"), "astra-cli").expiresIn()).isNull();
    }

    @Test
    void server_text_cannot_inject_markup() {
        status = 400;
        responseBody = "{\"error\":\"x\",\"error_description\":\"|@ @|red boom|@ @'!x!@ ${cli.name} \\u001b[31m\"}";

        assertThatThrownBy(() -> gateway.refresh(tokenUrl, RefreshToken.mkUnsafe("r"), "astra-cli"))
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

        assertThatThrownBy(() -> gateway.refresh(tokenUrl, RefreshToken.mkUnsafe("r"), "astra-cli"))
            .isInstanceOf(AstraCliException.class)
            .hasMessageContaining("server_error")
            .hasMessageNotContaining("leak");
    }

    @Test
    void unreadable_response_is_reported_as_an_error() {
        responseBody = "<html>not json</html>";

        assertThatThrownBy(() -> gateway.refresh(tokenUrl, RefreshToken.mkUnsafe("r"), "astra-cli"))
            .isInstanceOf(AstraCliException.class);
    }

    @Test
    void an_unreachable_token_endpoint_is_reported_without_echoing_the_refresh_token() throws IOException {
        int closedPort;
        try (val socket = new ServerSocket(0, 0, InetAddress.getLoopbackAddress())) {
            closedPort = socket.getLocalPort();
        }
        val unreachable = "http://127.0.0.1:" + closedPort + "/v2/oauth/token";

        assertThatThrownBy(() -> gateway.refresh(unreachable, RefreshToken.mkUnsafe("old-refresh"), "astra-cli"))
            .isInstanceOf(AstraCliException.class)
            .isNotInstanceOf(InvalidGrantException.class)
            .hasMessageContaining("Could not reach the login server")
            .hasMessageNotContaining("old-refresh");
    }

    @Test
    void a_gateway_error_page_is_not_mistaken_for_a_rejected_refresh_token() {
        status = 502;
        responseBody = "<html>Bad Gateway</html>";

        assertThatThrownBy(() -> gateway.refresh(tokenUrl, RefreshToken.mkUnsafe("r"), "astra-cli"))
            .isInstanceOf(AstraCliException.class)
            .isNotInstanceOf(InvalidGrantException.class)
            .hasMessageContaining("HTTP 502");
    }
}
