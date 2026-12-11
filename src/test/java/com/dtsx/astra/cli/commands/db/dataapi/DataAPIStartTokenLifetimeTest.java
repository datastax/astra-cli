package com.dtsx.astra.cli.commands.db.dataapi;

import com.dtsx.astra.cli.core.config.WebLoginRefresher;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

class DataAPIStartTokenLifetimeTest {
    @Test
    void repl_renews_a_login_token_with_less_than_ten_minutes_left() {
        assertThat(new DataAPIReplCmd().minTokenLifetime()).isEqualTo(Duration.ofMinutes(10));
    }

    @Test
    void exec_renews_a_login_token_with_less_than_ten_minutes_left() {
        assertThat(new DataAPIExecCmd().minTokenLifetime()).isEqualTo(Duration.ofMinutes(10));
    }

    @Test
    void script_margin_is_longer_than_the_default_margin() {
        assertThat(DataAPIStartImpl.SCRIPT_MIN_TOKEN_LIFETIME).isGreaterThan(WebLoginRefresher.REFRESH_MARGIN);
    }
}
