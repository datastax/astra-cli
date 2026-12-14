package com.dtsx.astra.cli.unit.commands;

import com.dtsx.astra.cli.commands.LogoutCmd;
import com.dtsx.astra.cli.core.config.ProfileName;
import com.dtsx.astra.cli.operations.LogoutOperation.LoggedOut;
import com.dtsx.astra.cli.operations.LogoutOperation.Revocation;
import com.dtsx.astra.cli.testlib.extensions.context.TestCliContext;
import com.dtsx.astra.cli.testlib.extensions.context.UseTestCtx;
import lombok.SneakyThrows;
import lombok.val;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Checks the text printed by {@link LogoutCmd} for the three revocation outcomes.
 * The operation itself is covered by {@link LogoutOperationTest}.
 */
public class LogoutCmdTest {

    @UseTestCtx(fs = "jimfs")
    private TestCliContext ctx;

    private static final ProfileName WEB = ProfileName.mkUnsafe("web");

    @SneakyThrows
    private LogoutCmd cmd() {
        val cmd = new LogoutCmd();
        cmd.initCtx(ctx.ref());
        // $profileName field is public in LogoutCmd, but set it via reflection to avoid picocli @Parameters parsing
        Field f = LogoutCmd.class.getDeclaredField("$profileName");
        f.setAccessible(true);
        f.set(cmd, java.util.Optional.of(WEB));
        return cmd;
    }

    private String render(LogoutCmd cmd, LoggedOut result) {
        val output = cmd.execute(() -> result);
        return output.render(ctx.get());
    }

    @Test
    void revoked_says_the_server_revoked_and_that_the_linked_astracs_token_is_expired() {
        val cmd = cmd();
        val result = new LoggedOut(List.of(WEB), Revocation.REVOKED);

        val text = render(cmd, result);

        assertThat(text).contains("Logged out");
        assertThat(text).contains("web");
        assertThat(text).contains("revoked at the login server");
        assertThat(text).contains("expires the linked AstraCS token");
        assertThat(text).doesNotContain("DevOps");
        assertThat(text).doesNotContain("stays valid");
    }

    @Test
    void server_failed_says_the_grant_may_still_be_active_and_the_token_stays_valid() {
        val cmd = cmd();
        val result = new LoggedOut(List.of(WEB), Revocation.FAILED);

        val text = render(cmd, result);

        assertThat(text).contains("Logged out");
        assertThat(text).contains("could not be revoked");
        assertThat(text).contains("grant may still be active");
        assertThat(text).contains("stays valid until it expires");
        assertThat(text).doesNotContain("DevOps");
    }

    @Test
    void no_endpoint_says_the_grant_may_still_be_active_and_the_token_stays_valid() {
        val cmd = cmd();
        val result = new LoggedOut(List.of(WEB), Revocation.NOT_ATTEMPTED);

        val text = render(cmd, result);

        assertThat(text).contains("Logged out");
        assertThat(text).contains("no revocation endpoint is stored");
        assertThat(text).contains("grant may still be active");
        assertThat(text).contains("stays valid until it expires");
        assertThat(text).doesNotContain("DevOps");
    }
}
