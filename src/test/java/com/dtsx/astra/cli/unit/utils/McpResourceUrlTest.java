package com.dtsx.astra.cli.unit.utils;

import com.dtsx.astra.cli.utils.McpResourceUrl;
import com.dtsx.astra.sdk.utils.AstraEnvironment;
import lombok.val;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class McpResourceUrlTest {
    private static final String DB = "1e609420-3120-499d-bc90-60af90190ef5-us-east-2";

    @Test
    void derives_the_mcp_url_for_each_environment() {
        assertThat(McpResourceUrl.fromDatabaseEndpoint("https://" + DB + ".apps.astra.datastax.com"))
            .isEqualTo("https://" + DB + ".apps.astra.datastax.com/api/json/v1/mcp");
        assertThat(McpResourceUrl.fromDatabaseEndpoint("https://" + DB + ".apps.astra-dev.datastax.com"))
            .isEqualTo("https://" + DB + ".apps.astra-dev.datastax.com/api/json/v1/mcp");
        assertThat(McpResourceUrl.fromDatabaseEndpoint("https://" + DB + ".apps.astra-test.datastax.com"))
            .isEqualTo("https://" + DB + ".apps.astra-test.datastax.com/api/json/v1/mcp");
    }

    @Test
    void ignores_surrounding_whitespace_path_query_and_host_case() {
        assertThat(McpResourceUrl.fromDatabaseEndpoint(" https://" + DB.toUpperCase() + ".apps.astra.datastax.com/api/json/v1/ks?x=1 "))
            .isEqualTo("https://" + DB + ".apps.astra.datastax.com/api/json/v1/mcp");
    }

    @Test
    void rejects_anything_that_is_not_an_https_astra_database_endpoint() {
        for (val endpoint : new String[] {
            "http://" + DB + ".apps.astra.datastax.com",
            DB + ".apps.astra.datastax.com",
            "https://example.com",
            "https://" + DB + ".apps.astra.datastax.com.example.com",
            "https://" + DB + ".example.com/.apps.astra.datastax.com",
            "https://evil@" + DB + ".apps.astra.datastax.com",
            "https://" + DB + ".apps.astra.datastax.com:8443",
            "https://my-db.apps.astra.datastax.com",
            "https://1e609420-3120-499d-bc90-60af90190ef5.apps.astra.datastax.com",
            "https://" + DB.replace("us-east-2", "a.b") + ".apps.astra.datastax.com",
        }) {
            assertThatThrownBy(() -> McpResourceUrl.fromDatabaseEndpoint(endpoint))
                .as(endpoint)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Not a valid Astra database endpoint");
        }
    }

    @Test
    void database_url_is_the_endpoint_origin_without_path_query_or_host_case() {
        assertThat(McpResourceUrl.databaseUrl("https://" + DB + ".apps.astra.datastax.com"))
            .isEqualTo("https://" + DB + ".apps.astra.datastax.com");
        assertThat(McpResourceUrl.databaseUrl(" https://" + DB.toUpperCase() + ".apps.astra-dev.datastax.com/api/json/v1/ks?x=1 "))
            .isEqualTo("https://" + DB + ".apps.astra-dev.datastax.com");
    }

    @Test
    void database_url_rejects_anything_that_is_not_an_https_astra_database_endpoint() {
        assertThatThrownBy(() -> McpResourceUrl.databaseUrl("https://example.com"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Not a valid Astra database endpoint");
    }

    @Test
    void environment_follows_the_apps_domain_of_the_resource() {
        assertThat(McpResourceUrl.environmentOf("https://" + DB + ".apps.astra.datastax.com/v1/mcp")).isEqualTo(AstraEnvironment.PROD);
        assertThat(McpResourceUrl.environmentOf("https://" + DB + ".apps.astra-dev.datastax.com/v1/mcp")).isEqualTo(AstraEnvironment.DEV);
        assertThat(McpResourceUrl.environmentOf("https://" + DB + ".apps.astra-test.datastax.com/v1/mcp")).isEqualTo(AstraEnvironment.TEST);
    }

    @Test
    void environment_falls_back_to_prod_for_unknown_or_unparseable_resources() {
        assertThat(McpResourceUrl.environmentOf("https://explicit.example/v1/mcp")).isEqualTo(AstraEnvironment.PROD);
        assertThat(McpResourceUrl.environmentOf("not a uri %%")).isEqualTo(AstraEnvironment.PROD);
    }
}
