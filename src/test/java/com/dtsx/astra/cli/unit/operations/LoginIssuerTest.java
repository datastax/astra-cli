package com.dtsx.astra.cli.unit.operations;

import com.dtsx.astra.cli.operations.LoginOperation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

class LoginIssuerTest {
    @ParameterizedTest
    @CsvSource({
        "https://dev.accounts.datastax.com/session-service/v1/login, https://dev.accounts.datastax.com",
        "https://dev.accounts.datastax.com/session-service/, https://dev.accounts.datastax.com",
        "https://dev.accounts.datastax.com/session-service, https://dev.accounts.datastax.com",
        "https://dev.accounts.datastax.com, https://dev.accounts.datastax.com",
        "https://dev.accounts.datastax.com/, https://dev.accounts.datastax.com",
        "https://astra.datastax.com/v1/login, https://astra.datastax.com",
        "http://127.0.0.1:8080/v1/login, http://127.0.0.1:8080",
    })
    void issuer_is_the_origin_of_the_login_url(String loginUrl, String expectedIssuer) {
        assertThat(LoginOperation.issuerFor(loginUrl)).isEqualTo(expectedIssuer);
    }

    @Test
    void whitespace_around_the_url_is_ignored() {
        assertThat(LoginOperation.issuerFor("  https://host.example/session-service/v1/login \n")).isEqualTo("https://host.example");
    }

    @Test
    void a_value_that_is_not_an_absolute_url_is_passed_on_so_discovery_reports_it() {
        assertThat(LoginOperation.issuerFor("not a url//")).isEqualTo("not a url");
        assertThat(LoginOperation.issuerFor("host.example/v1/login/")).isEqualTo("host.example/v1/login");
    }
}
