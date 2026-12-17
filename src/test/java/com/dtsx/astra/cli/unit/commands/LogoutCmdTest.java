package com.dtsx.astra.cli.unit.commands;

import com.dtsx.astra.cli.commands.LogoutCmd;
import com.dtsx.astra.cli.core.config.AstraConfig;
import com.dtsx.astra.cli.core.config.ProfileName;
import com.dtsx.astra.cli.core.models.AstraToken;
import com.dtsx.astra.cli.core.properties.CliPropertiesImpl;
import com.dtsx.astra.cli.operations.LogoutOperation.LogoutResult;
import com.dtsx.astra.cli.operations.LogoutOperation.ProfileNotFound;
import com.dtsx.astra.cli.operations.Operation;
import com.dtsx.astra.cli.operations.LogoutOperation.LoggedOut;
import com.dtsx.astra.cli.operations.LogoutOperation.Revocation;
import com.dtsx.astra.cli.testlib.extensions.context.TestCliContext;
import com.dtsx.astra.cli.testlib.extensions.context.UseTestCtx;
import com.dtsx.astra.sdk.utils.AstraEnvironment;
import lombok.val;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Checks the text printed by {@link LogoutCmd} for the three revocation outcomes.
 * The operation itself is covered by {@link LogoutOperationTest}.
 */
public class LogoutCmdTest {

    @UseTestCtx(fs = "jimfs")
    private TestCliContext ctx;

    private static final ProfileName WEB = ProfileName.mkUnsafe("web");
    private static final String JWT = "eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJ4In0.c2lnbmF0dXJl";

    private LogoutCmd cmd() {
        val cmd = new LogoutCmd();
        cmd.initCtx(ctx.ref());
        cmd.$profileName = Optional.of(WEB);
        return cmd;
    }

    private static class OpExposingLogoutCmd extends LogoutCmd {
        Operation<LogoutResult> op() {
            return mkOperation();
        }
    }

    private LogoutResult logout(Optional<ProfileName> flag, @Nullable String envProfile) {
        ctx.modify(c -> c.withProperties(new CliPropertiesImpl() {
            @Override
            public String useProfile() {
                return envProfile;
            }
        }));

        val cmd = new OpExposingLogoutCmd();
        cmd.initCtx(ctx.ref());
        cmd.$profileName = flag;
        return cmd.op().execute();
    }

    private void webLogin(AstraConfig config, String name) {
        config.modify(c -> c.createWebProfile(ProfileName.mkUnsafe(name), AstraToken.mkUnsafe(JWT), name + "-refresh", Instant.ofEpochSecond(2_000_000_000L), AstraEnvironment.PROD));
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
        assertThat(text).contains("linked AstraCS token expires too");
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

    @Test
    void logs_out_of_the_profile_named_by_the_environment_when_there_is_no_flag() {
        val config = AstraConfig.readAstraConfigFile(ctx.get(), null, true);
        webLogin(config, "work");
        webLogin(config, "other");

        val result = logout(Optional.empty(), "work");

        assertThat(result).isEqualTo(new LoggedOut(List.of(ProfileName.mkUnsafe("work")), Revocation.NOT_ATTEMPTED));
        assertThat(AstraConfig.readAstraConfigFile(ctx.get(), null, false).lookupProfile(ProfileName.mkUnsafe("other"))).isPresent();
    }

    @Test
    void the_flag_wins_over_the_environment() {
        val config = AstraConfig.readAstraConfigFile(ctx.get(), null, true);
        webLogin(config, "work");
        webLogin(config, "other");

        val result = logout(Optional.of(ProfileName.mkUnsafe("other")), "work");

        assertThat(result).isEqualTo(new LoggedOut(List.of(ProfileName.mkUnsafe("other")), Revocation.NOT_ATTEMPTED));
    }

    @Test
    void falls_back_to_the_default_profile_when_nothing_is_set() {
        AstraConfig.readAstraConfigFile(ctx.get(), null, true);

        assertThat(logout(Optional.empty(), null)).isEqualTo(new ProfileNotFound(ProfileName.DEFAULT));
    }
}
