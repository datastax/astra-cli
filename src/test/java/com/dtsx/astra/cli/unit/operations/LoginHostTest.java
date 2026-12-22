package com.dtsx.astra.cli.unit.operations;

import com.dtsx.astra.cli.operations.LoginOperation;
import com.dtsx.astra.sdk.utils.AstraEnvironment;
import lombok.val;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

public class LoginHostTest {
    // each must equal the issuer the login server publishes, which is the host of its configured public URL
    @ParameterizedTest
    @CsvSource({
        "PROD, https://accounts.datastax.com",
        "DEV,  https://dev.accounts.datastax.com",
        "TEST, https://test.accounts.datastax.com",
    })
    void each_environment_has_its_own_login_server(String env, String issuer) {
        val loginUrl = AstraEnvironment.valueOf(env).getLoginUrl();

        assertThat(loginUrl).map(LoginOperation::issuerFor).hasValue(issuer);
    }
}
