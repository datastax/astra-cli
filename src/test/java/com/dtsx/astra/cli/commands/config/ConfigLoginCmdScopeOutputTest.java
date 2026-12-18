package com.dtsx.astra.cli.commands.config;

import com.dtsx.astra.cli.core.config.ProfileName;
import com.dtsx.astra.cli.operations.LoginOperation.LoginSuccess;
import com.dtsx.astra.cli.testlib.extensions.context.TestCliContext;
import com.dtsx.astra.cli.testlib.extensions.context.UseTestCtx;
import lombok.val;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Checks the scope comparison text printed by {@link ConfigLoginCmd} after a successful login.
 * The browser flow itself is covered by {@link com.dtsx.astra.cli.unit.commands.LoginCmdTest}.
 */
public class ConfigLoginCmdScopeOutputTest {

    @UseTestCtx(fs = "jimfs")
    private TestCliContext ctx;

    private static final ProfileName WEB = ProfileName.mkUnsafe("web");

    private String render(LoginSuccess result) {
        val cmd = new ConfigLoginCmd();
        cmd.initCtx(ctx.ref());
        val output = cmd.executeHuman(() -> result);
        return output.renderAsHuman(ctx.get());
    }

    @Test
    void no_scope_in_grant_prints_no_scope_line() {
        val text = render(new LoginSuccess(WEB, false, Optional.empty(), Optional.empty()));

        assertThat(text).doesNotContain("Scope");
        assertThat(text).doesNotContain("scope");
    }

    @Test
    void granted_scope_without_a_requested_scope_prints_the_granted_scope() {
        val text = render(new LoginSuccess(WEB, false, Optional.empty(), Optional.of("astra:db:read")));

        assertThat(text).contains("Scope: astra:db:read");
        assertThat(text).doesNotContain("Requested");
        assertThat(text).doesNotContain("Granted");
    }

    @Test
    void matching_scope_prints_once_without_a_difference_note() {
        val text = render(new LoginSuccess(WEB, false, Optional.of("astra:db:read"), Optional.of("astra:db:read")));

        assertThat(text).contains("Scope: astra:db:read");
        assertThat(text).doesNotContain("Requested");
        assertThat(text).doesNotContain("different");
    }

    @Test
    void different_scope_prints_both_and_a_plain_note() {
        val text = render(new LoginSuccess(WEB, false,
            Optional.of("astra:db:read astra:db:write"),
            Optional.of("astra:db:read")
        ));

        assertThat(text).contains("Requested scope: astra:db:read astra:db:write");
        assertThat(text).contains("Granted scope:   astra:db:read");
        assertThat(text).contains("different scope");
        assertThat(text).doesNotContain("Error");
    }

    @Test
    void non_default_profile_includes_config_use_hint_and_created_message() {
        val text = render(new LoginSuccess(WEB, false, Optional.empty(), Optional.empty()));

        assertThat(text).contains("Profile").contains("successfully created.");
        assertThat(text).doesNotContain("and set as default");
        assertThat(text).contains("Set it as the default profile:");
        assertThat(text).contains("config use 'web'");
    }

    @Test
    void default_profile_includes_created_and_set_as_default_message_and_no_use_hint() {
        val text = render(new LoginSuccess(ProfileName.DEFAULT, true, Optional.empty(), Optional.empty()));

        assertThat(text).contains("Profile").contains("successfully created and set as default.");
        assertThat(text).doesNotContain("config use 'default'");
    }
}
