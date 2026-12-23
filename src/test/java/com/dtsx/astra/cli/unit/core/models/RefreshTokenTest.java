package com.dtsx.astra.cli.unit.core.models;

import com.dtsx.astra.cli.core.models.RefreshToken;
import com.dtsx.astra.cli.testlib.extensions.context.TestCliContext;
import com.dtsx.astra.cli.testlib.extensions.context.UseTestCtx;
import lombok.val;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

public class RefreshTokenTest {
    @UseTestCtx
    private TestCliContext ctx;

    @Test
    public void mk_unsafe_and_unwrap() {
        val secret = "refresh-secret-12345";
        val token = RefreshToken.mkUnsafe(secret);

        assertThat(token.unsafeUnwrap()).isEqualTo(secret);
    }

    @Test
    public void to_string_and_highlight_never_leak_secret() {
        val secret = "super-secret-refresh-token";
        val token = RefreshToken.mkUnsafe(secret);

        assertThat(token.toString()).doesNotContain(secret);
        assertThat(token.toString()).isEqualTo("********");
        assertThat(token.highlight(ctx.get())).doesNotContain(secret);
    }

    @Test
    public void equals_and_hash_code() {
        val token1 = RefreshToken.mkUnsafe("token1");
        val token2 = RefreshToken.mkUnsafe("token1");
        val token3 = RefreshToken.mkUnsafe("token2");

        assertThat(token1).isEqualTo(token2);
        assertThat(token1.hashCode()).isEqualTo(token2.hashCode());
        assertThat(token1).isNotEqualTo(token3);
    }
}
