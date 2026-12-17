package com.dtsx.astra.cli.unit.commands;

import com.dtsx.astra.cli.core.config.AstraConfig;
import com.dtsx.astra.cli.core.config.ProfileName;
import com.dtsx.astra.cli.core.models.AstraToken;
import com.dtsx.astra.cli.operations.AuthSwitchOperation;
import com.dtsx.astra.cli.operations.AuthSwitchOperation.SwitchRequest;
import com.dtsx.astra.cli.operations.AuthSwitchOperation.SwitchResult;
import com.dtsx.astra.cli.operations.LoginOperation.LoginCancelled;
import com.dtsx.astra.cli.operations.LoginOperation.LoginError;
import com.dtsx.astra.cli.operations.LoginOperation.LoginRequest;
import com.dtsx.astra.cli.operations.LoginOperation.LoginResult;
import com.dtsx.astra.cli.operations.LoginOperation.LoginSuccess;
import com.dtsx.astra.cli.testlib.Fixtures;
import com.dtsx.astra.cli.testlib.extensions.context.TestCliContext;
import com.dtsx.astra.cli.testlib.extensions.context.UseTestCtx;
import com.dtsx.astra.sdk.utils.AstraEnvironment;
import lombok.val;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

import static com.dtsx.astra.cli.unit.utils.JwtUtilsTest.jwtWithPayload;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for AuthSwitchOperation.
 *
 * The browser login is replaced by a recording stand-in, so nothing here touches the network.
 * A jimfs-backed TestCliContext provides an in-memory config file.
 */
public class AuthSwitchCmdTest {

    @UseTestCtx(fs = "jimfs")
    private TestCliContext ctx;

    private static final String VALID_JWT = jwtWithPayload("{\"sub\":\"user\",\"exp\":4102444800}"); // year 2100
    private static final String OTHER_VALID_JWT = jwtWithPayload("{\"sub\":\"other\",\"exp\":4102444800}");
    private static final String EXPIRED_JWT = jwtWithPayload("{\"sub\":\"user\",\"exp\":1}");
    private static final String NEW_JWT = jwtWithPayload("{\"sub\":\"user\",\"exp\":4102444801}");

    private static final ProfileName DEFAULT = ProfileName.DEFAULT;
    private static final ProfileName STAGING = ProfileName.mkUnsafe("staging");

    /** Stands in for the browser login; records its requests and answers with the given result. */
    private class FakeLogin implements Function<LoginRequest, LoginResult> {
        final List<LoginRequest> requests = new ArrayList<>();
        final LoginResult result;

        FakeLogin(LoginResult result) {
            this.result = result;
        }

        @Override
        public LoginResult apply(LoginRequest request) {
            requests.add(request);

            if (result instanceof LoginSuccess) {
                // what LoginOperation does on success: replace the profile and make it the default
                AstraConfig.readAstraConfigFile(ctx.get(), null, true).modify(modCtx -> {
                    modCtx.deleteProfile(request.profileName().orElseThrow());
                    modCtx.createWebProfile(request.profileName().orElseThrow(), AstraToken.mkUnsafe(NEW_JWT), null, null, AstraEnvironment.PROD);
                    modCtx.setDefault(request.profileName().orElseThrow());
                });
            }
            return result;
        }
    }

    private void createProfiles(Object... nameAndTokenPairs) {
        val config = AstraConfig.readAstraConfigFile(ctx.get(), null, true);

        config.modify(modCtx -> {
            for (int i = 0; i < nameAndTokenPairs.length; i += 2) {
                val name = (ProfileName) nameAndTokenPairs[i];
                val token = AstraToken.mkUnsafe((String) nameAndTokenPairs[i + 1]);
                if (token.unsafeUnwrap().startsWith("eyJ")) {
                    modCtx.createWebProfile(name, token, null, null, AstraEnvironment.PROD);
                } else {
                    modCtx.createProfile(name, token, AstraEnvironment.PROD);
                }
            }
        });
    }

    private String tokenOf(ProfileName name) {
        return AstraConfig.readAstraConfigFile(ctx.get(), null, false)
            .lookupProfile(name).orElseThrow()
            .token().unsafeUnwrap();
    }

    private SwitchResult runSwitch(Optional<ProfileName> profile, FakeLogin login) {
        return new AuthSwitchOperation(ctx.get(), new SwitchRequest(Optional.empty(), profile, Optional.empty()), login).execute();
    }

    @Test
    void switches_to_a_profile_with_a_valid_token_without_logging_in() {
        createProfiles(DEFAULT, OTHER_VALID_JWT, STAGING, VALID_JWT);
        val login = new FakeLogin(new LoginError("must not be called"));

        val result = runSwitch(Optional.of(STAGING), login);

        assertThat(result).isEqualTo(new AuthSwitchOperation.Switched(STAGING, false));
        assertThat(login.requests).isEmpty();
        assertThat(tokenOf(DEFAULT)).isEqualTo(VALID_JWT);
        assertThat(tokenOf(STAGING)).isEqualTo(VALID_JWT);
    }

    @Test
    void tokens_that_are_not_jwts_count_as_valid() {
        createProfiles(DEFAULT, OTHER_VALID_JWT, STAGING, Fixtures.Token.unsafeUnwrap());
        val login = new FakeLogin(new LoginError("must not be called"));

        val result = runSwitch(Optional.of(STAGING), login);

        assertThat(result).isEqualTo(new AuthSwitchOperation.Switched(STAGING, false));
        assertThat(login.requests).isEmpty();
        assertThat(tokenOf(DEFAULT)).isEqualTo(Fixtures.Token.unsafeUnwrap());
    }

    @Test
    void defaults_to_the_default_profile_and_leaves_it_alone_when_valid() {
        createProfiles(DEFAULT, VALID_JWT);
        val login = new FakeLogin(new LoginError("must not be called"));

        val result = runSwitch(Optional.empty(), login);

        assertThat(result).isEqualTo(new AuthSwitchOperation.Switched(DEFAULT, false));
        assertThat(login.requests).isEmpty();
        assertThat(tokenOf(DEFAULT)).isEqualTo(VALID_JWT);
    }

    @Test
    void runs_the_browser_login_for_the_profile_when_its_token_has_expired() {
        createProfiles(DEFAULT, OTHER_VALID_JWT, STAGING, EXPIRED_JWT);
        val login = new FakeLogin(new LoginSuccess(STAGING, true, Optional.empty(), Optional.empty()));
        val db = "https://1e609420-3120-499d-bc90-60af90190ef5-us-east-2.apps.astra.datastax.com";

        val result = new AuthSwitchOperation(
            ctx.get(),
            new SwitchRequest(Optional.of("http://localhost:1/v1/login"), Optional.of(STAGING), Optional.of(db)),
            login
        ).execute();

        assertThat(result).isEqualTo(new AuthSwitchOperation.Switched(STAGING, true));
        assertThat(login.requests).containsExactly(new LoginRequest(
            Optional.of("http://localhost:1/v1/login"), Optional.of(STAGING), true, Optional.empty(), Optional.of(db), Optional.empty()
        ));
        assertThat(tokenOf(STAGING)).isEqualTo(NEW_JWT);
        assertThat(tokenOf(DEFAULT)).isEqualTo(NEW_JWT);
        assertThat(ctx.rawOutput()).anySatisfy(line ->
            assertThat(line.unwrap()).contains("staging").contains("expired").contains("browser"));
    }

    @Test
    void the_browser_login_asks_for_the_scope_and_resource_the_expired_login_asked_for() {
        createProfiles(STAGING, EXPIRED_JWT);
        AstraConfig.readAstraConfigFile(ctx.get(), null, true).modify(modCtx -> modCtx.setLoginGrant(STAGING, new AstraConfig.LoginGrant(
            Optional.of("astra:db:read"), Optional.of("https://db.example"), Optional.empty(), List.of(),
            "https://auth.example/authorize", "https://auth.example/token", Optional.empty()
        )));
        val login = new FakeLogin(new LoginSuccess(STAGING, true, Optional.empty(), Optional.empty()));

        runSwitch(Optional.of(STAGING), login);

        assertThat(login.requests).singleElement().satisfies(r -> {
            assertThat(r.scope()).contains("astra:db:read");
            assertThat(r.resource()).contains("https://db.example");
        });
    }

    @Test
    void a_database_given_on_the_command_line_replaces_the_stored_resource() {
        createProfiles(STAGING, EXPIRED_JWT);
        AstraConfig.readAstraConfigFile(ctx.get(), null, true).modify(modCtx -> modCtx.setLoginGrant(STAGING, new AstraConfig.LoginGrant(
            Optional.empty(), Optional.of("https://old-db.example"), Optional.empty(), List.of(),
            "https://auth.example/authorize", "https://auth.example/token", Optional.empty()
        )));
        val login = new FakeLogin(new LoginSuccess(STAGING, true, Optional.empty(), Optional.empty()));
        val db = "https://1e609420-3120-499d-bc90-60af90190ef5-us-east-2.apps.astra.datastax.com";

        new AuthSwitchOperation(ctx.get(), new SwitchRequest(Optional.empty(), Optional.of(STAGING), Optional.of(db)), login).execute();

        assertThat(login.requests).singleElement().satisfies(r -> {
            assertThat(r.resource()).isEmpty();
            assertThat(r.database()).contains(db);
        });
    }

    @Test
    void runs_the_browser_login_for_an_expired_default_profile() {
        createProfiles(DEFAULT, EXPIRED_JWT);
        val login = new FakeLogin(new LoginSuccess(DEFAULT, true, Optional.empty(), Optional.empty()));

        val result = runSwitch(Optional.empty(), login);

        assertThat(result).isEqualTo(new AuthSwitchOperation.Switched(DEFAULT, true));
        assertThat(login.requests).hasSize(1);
        assertThat(login.requests.getFirst().profileName()).contains(DEFAULT);
        assertThat(tokenOf(DEFAULT)).isEqualTo(NEW_JWT);
    }

    @Test
    void reports_a_cancelled_login_and_keeps_the_profiles_unchanged() {
        createProfiles(DEFAULT, OTHER_VALID_JWT, STAGING, EXPIRED_JWT);
        val login = new FakeLogin(new LoginCancelled());

        val result = runSwitch(Optional.of(STAGING), login);

        assertThat(result).isEqualTo(new AuthSwitchOperation.LoginCancelled(STAGING));
        assertThat(tokenOf(STAGING)).isEqualTo(EXPIRED_JWT);
        assertThat(tokenOf(DEFAULT)).isEqualTo(OTHER_VALID_JWT);
    }

    @Test
    void reports_a_failed_login_with_its_message() {
        createProfiles(STAGING, EXPIRED_JWT);
        val login = new FakeLogin(new LoginError("Token exchange failed: HTTP 400"));

        val result = runSwitch(Optional.of(STAGING), login);

        assertThat(result).isEqualTo(new AuthSwitchOperation.LoginFailed(STAGING, "Token exchange failed: HTTP 400"));
        assertThat(tokenOf(STAGING)).isEqualTo(EXPIRED_JWT);
    }

    @Test
    void reports_an_unknown_profile_without_logging_in() {
        createProfiles(DEFAULT, VALID_JWT);
        val login = new FakeLogin(new LoginError("must not be called"));

        val result = runSwitch(Optional.of(ProfileName.mkUnsafe("ghost")), login);

        assertThat(result).isEqualTo(new AuthSwitchOperation.ProfileNotFound(ProfileName.mkUnsafe("ghost")));
        assertThat(login.requests).isEmpty();
        assertThat(tokenOf(DEFAULT)).isEqualTo(VALID_JWT);
    }

    @Test
    void reports_a_missing_default_profile_without_logging_in() {
        createProfiles(STAGING, VALID_JWT);
        val login = new FakeLogin(new LoginError("must not be called"));

        val result = runSwitch(Optional.empty(), login);

        assertThat(result).isEqualTo(new AuthSwitchOperation.ProfileNotFound(DEFAULT));
        assertThat(login.requests).isEmpty();
    }
}
