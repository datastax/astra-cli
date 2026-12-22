package com.dtsx.astra.cli.unit.utils;

import com.dtsx.astra.cli.core.exceptions.AstraCliException;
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
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class WebLoginGatewayTest {
    private HttpServer server;
    private WebLoginGatewayImpl gateway;
    private String revokeUrl;

    @UseTestCtx(fs = "jimfs")
    private TestCliContext ctx;

    private final List<Map<String, String>> requests = new ArrayList<>();
    private int status = 200;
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
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
        });
        server.start();
        val base = "http://127.0.0.1:" + server.getAddress().getPort();
        gateway = new WebLoginGatewayImpl(ctx.get());
        revokeUrl = base + "/v2/oauth/revoke";
    }

    @AfterEach
    void stop() {
        server.stop(0);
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
}
