package com.dtsx.astra.cli.unit.utils;

import com.dtsx.astra.cli.utils.DatabaseUrlUtils;
import com.dtsx.astra.sdk.utils.AstraEnvironment;
import lombok.val;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class DatabaseUrlUtilsTest {
    private static final String DB = "1e609420-3120-499d-bc90-60af90190ef5-us-east-2";

    @Test
    void database_url_is_the_endpoint_origin_without_path_query_or_host_case() {
        assertThat(DatabaseUrlUtils.databaseUrl("https://" + DB + ".apps.astra.datastax.com"))
            .isEqualTo("https://" + DB + ".apps.astra.datastax.com");
        assertThat(DatabaseUrlUtils.databaseUrl(" https://" + DB.toUpperCase() + ".apps.astra-dev.datastax.com/api/json/v1/ks?x=1 "))
            .isEqualTo("https://" + DB + ".apps.astra-dev.datastax.com");
    }

    @Test
    void database_url_rejects_anything_that_is_not_an_https_astra_database_endpoint() {
        assertThatThrownBy(() -> DatabaseUrlUtils.databaseUrl("https://example.com"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Not a valid Astra database endpoint");
    }

    @Test
    void database_url_rejects_non_database_endpoints() {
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
            assertThatThrownBy(() -> DatabaseUrlUtils.databaseUrl(endpoint))
                .as(endpoint)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Not a valid Astra database endpoint");
        }
    }

    @Test
    void environment_follows_the_apps_domain_of_the_resource() {
        assertThat(DatabaseUrlUtils.environmentOf("https://" + DB + ".apps.astra.datastax.com/v1/path")).isEqualTo(AstraEnvironment.PROD);
        assertThat(DatabaseUrlUtils.environmentOf("https://" + DB + ".apps.astra-dev.datastax.com/v1/path")).isEqualTo(AstraEnvironment.DEV);
        assertThat(DatabaseUrlUtils.environmentOf("https://" + DB + ".apps.astra-test.datastax.com/v1/path")).isEqualTo(AstraEnvironment.TEST);
    }

    @Test
    void environment_falls_back_to_prod_for_unknown_or_unparseable_resources() {
        assertThat(DatabaseUrlUtils.environmentOf("https://explicit.example/v1/path")).isEqualTo(AstraEnvironment.PROD);
        assertThat(DatabaseUrlUtils.environmentOf("not a uri %%")).isEqualTo(AstraEnvironment.PROD);
    }
}
