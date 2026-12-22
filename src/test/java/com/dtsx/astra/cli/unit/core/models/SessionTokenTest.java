package com.dtsx.astra.cli.unit.core.models;

import com.dtsx.astra.cli.core.models.SessionToken;
import lombok.val;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

public class SessionTokenTest {
    @Test
    public void mk_unsafe_and_unwrap() {
        val jwt = "eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJ1c2VyMSJ9.sig";
        val token = SessionToken.mkUnsafe(jwt);

        assertThat(token.unsafeUnwrap()).isEqualTo(jwt);
    }

    @Test
    public void to_string_masks_secret() {
        val jwt = "eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJ1c2VyMSJ9.sig";
        val token = SessionToken.mkUnsafe(jwt);

        assertThat(token.toString())
            .doesNotContain(".eyJzdWIiOiJ1c2VyMSJ9.")
            .contains("****");
    }

    @Test
    public void equals_and_hash_code() {
        val token1 = SessionToken.mkUnsafe("token1");
        val token2 = SessionToken.mkUnsafe("token1");
        val token3 = SessionToken.mkUnsafe("token2");

        assertThat(token1).isEqualTo(token2);
        assertThat(token1.hashCode()).isEqualTo(token2.hashCode());
        assertThat(token1).isNotEqualTo(token3);
    }
}
