package com.dtsx.astra.cli.unit.commands;

import com.dtsx.astra.cli.core.models.RefreshToken;
import com.dtsx.astra.cli.core.models.SessionToken;
import com.dtsx.astra.cli.commands.config.ConfigUseCmd;
import com.dtsx.astra.cli.core.config.AstraConfig;
import com.dtsx.astra.cli.core.config.ProfileName;
import com.dtsx.astra.cli.core.models.AstraToken;
import com.dtsx.astra.cli.core.output.formats.OutputType;
import com.dtsx.astra.cli.operations.config.ConfigUseOperation.ProfileSetAsDefault;
import com.dtsx.astra.cli.testlib.extensions.context.TestCliContext;
import com.dtsx.astra.cli.testlib.extensions.context.UseTestCtx;
import com.dtsx.astra.sdk.utils.AstraEnvironment;
import lombok.val;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static com.dtsx.astra.cli.unit.utils.JwtUtilsTest.jwtWithPayload;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Checks the text printed by {@link ConfigUseCmd} when the new default profile holds a browser login that has expired.
 */
public class ConfigUseCmdTest {

    @UseTestCtx(fs = "jimfs")
    private TestCliContext ctx;

    private static final ProfileName WEB = ProfileName.mkUnsafe("web");
    private static final String VALID_JWT = jwtWithPayload("{\"sub\":\"user\",\"exp\":4102444800}"); // year 2100
    private static final String EXPIRED_JWT = jwtWithPayload("{\"sub\":\"user\",\"exp\":1}");

    private static final String ASTRA_CS = "AstraCS:" + "x".repeat(24) + ":" + "y".repeat(64);

    private void webLogin(String jwt) {
        AstraConfig.readAstraConfigFile(ctx.get(), null, true).modify(c -> {
            c.createWebProfile(WEB, SessionToken.mkUnsafe(jwt), RefreshToken.mkUnsafe("refresh"), Instant.ofEpochSecond(2_000_000_000L), AstraEnvironment.PROD);
        });
    }

    private String render() {
        val cmd = new ConfigUseCmd();
        cmd.initCtx(ctx.ref());
        return cmd.execute(() -> new ProfileSetAsDefault(WEB)).render(ctx.get());
    }

    @Test
    void an_expired_login_gets_a_note_after_the_success_message() {
        webLogin(EXPIRED_JWT);

        val text = render();

        assertThat(text).contains("Default profile set to");
        assertThat(text).contains("The login for profile 'web' has expired. It is renewed on the next command that needs it; if that fails, run astra config login web.");
        assertThat(text.indexOf("Default profile set to")).isLessThan(text.indexOf("has expired"));
    }

    @Test
    void json_output_has_no_note() {
        webLogin(EXPIRED_JWT);
        ctx.modify(c -> c.withOutputType(OutputType.JSON));

        val text = render();

        assertThat(text).contains("Default profile set to");
        assertThat(text).doesNotContain("expired");
    }

    @Test
    void a_valid_login_gets_no_note() {
        webLogin(VALID_JWT);

        assertThat(render()).doesNotContain("expired");
    }

    @Test
    void an_astracs_profile_gets_no_note() {
        AstraConfig.readAstraConfigFile(ctx.get(), null, true).modify(c -> {
            c.createProfile(WEB, AstraToken.mkUnsafe(ASTRA_CS), AstraEnvironment.PROD);
        });

        assertThat(render()).doesNotContain("expired");
    }
}
