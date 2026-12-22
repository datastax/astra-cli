package com.dtsx.astra.cli.unit.operations;

import com.dtsx.astra.cli.core.models.RefreshToken;
import com.dtsx.astra.cli.core.models.SessionToken;
import com.dtsx.astra.cli.core.config.AstraConfig;
import com.dtsx.astra.cli.core.config.ProfileName;
import com.dtsx.astra.cli.core.exceptions.AstraCliException;
import com.dtsx.astra.cli.operations.LogoutOperation;
import com.dtsx.astra.cli.core.config.AstraConfig.LoginGrant;
import com.dtsx.astra.cli.operations.LogoutOperation.LoggedOut;
import com.dtsx.astra.cli.operations.LogoutOperation.Revocation;
import com.dtsx.astra.cli.operations.LogoutOperation.NotABrowserLogin;
import com.dtsx.astra.cli.operations.LogoutOperation.ProfileNotFound;
import com.dtsx.astra.cli.testlib.Fixtures;
import com.dtsx.astra.cli.testlib.extensions.context.TestCliContext;
import com.dtsx.astra.cli.testlib.extensions.context.UseTestCtx;
import com.dtsx.astra.sdk.utils.AstraEnvironment;
import lombok.SneakyThrows;
import lombok.val;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.BiConsumer;

import static com.dtsx.astra.cli.core.output.ExitCode.IO_ISSUE;
import static org.assertj.core.api.Assertions.assertThat;

public class LogoutOperationTest {
    private static final String JWT = "eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJ4In0.c2lnbmF0dXJl";
    private static final Instant EXPIRES_AT = Instant.ofEpochSecond(2_000_000_000L);
    private static final ProfileName WEB = ProfileName.mkUnsafe("web");

    @UseTestCtx(fs = "jimfs")
    private TestCliContext ctx;

    private static final String REVOKE_ENDPOINT = "https://auth.example/session-service/v2/oauth/revoke";

    private final List<String> revoked = new ArrayList<>();
    private final List<String> revokedEndpoints = new ArrayList<>();
    private boolean serverDown = false;

    private final BiConsumer<LoginGrant, String> revokeCall = (grant, token) -> {
        if (serverDown) {
            throw new AstraCliException(IO_ISSUE, "down");
        }
        revokedEndpoints.add(grant.revokeEndpoint().orElseThrow());
        revoked.add(token);
    };

    private LogoutOperation op(AstraConfig config) {
        return new LogoutOperation(config, WEB, revokeCall);
    }

    private AstraConfig config() {
        return AstraConfig.readAstraConfigFile(ctx.get(), null, true);
    }

    private void webLogin(AstraConfig config, String name, String refresh, AstraEnvironment env) {
        webLoginWithoutGrant(config, name, refresh, env);
        config.modify((c) -> c.setLoginGrant(ProfileName.mkUnsafe(name), new LoginGrant(
            Optional.empty(), List.of(), Optional.empty(), List.of(),
            "https://auth.example/session-service/v2/oauth/authorize", "https://auth.example/session-service/v2/oauth/token", Optional.of(REVOKE_ENDPOINT)
        )));
    }

    private void webLoginWithoutGrant(AstraConfig config, String name, String refresh, AstraEnvironment env) {
        config.modify((c) -> c.createWebProfile(ProfileName.mkUnsafe(name), SessionToken.mkUnsafe(JWT), RefreshToken.mkUnsafe(refresh), EXPIRES_AT, env));
    }

    /** A browser login with a stored grant but only the given token keys, as a hand-edited config file could hold; login itself always stores a refresh token and an expiry. */
    @SneakyThrows
    private AstraConfig configWithPartialWebLogin(String tokenKeys) {
        val path = ctx.get().path(".astrarc");
        Files.writeString(path, "[web]\nASTRA_SESSION_TOKEN=" + JWT + "\n" + tokenKeys + "\n");
        val config = AstraConfig.readAstraConfigFile(ctx.get(), path, false);
        config.modify((c) -> c.setLoginGrant(WEB, new LoginGrant(
            Optional.empty(), List.of(), Optional.empty(), List.of(),
            "https://auth.example/session-service/v2/oauth/authorize", "https://auth.example/session-service/v2/oauth/token", Optional.of(REVOKE_ENDPOINT)
        )));
        return config;
    }

    @Test
    void revokes_the_refresh_token_at_the_stored_endpoint_then_removes_the_profile() {
        val config = config();
        webLogin(config, "web", "the-refresh", AstraEnvironment.DEV);

        val result = op(config).execute();

        assertThat(result).isEqualTo(new LoggedOut(List.of(WEB), Revocation.REVOKED));
        assertThat(revoked).containsExactly("the-refresh");
        assertThat(revokedEndpoints).containsExactly(REVOKE_ENDPOINT);
        assertThat(config.profiles()).isEmpty();
    }

    @Test
    void does_not_call_the_server_when_no_revocation_endpoint_is_stored_and_says_so() {
        val config = config();
        webLoginWithoutGrant(config, "web", "the-refresh", AstraEnvironment.PROD);

        val result = op(config).execute();

        assertThat(result).isEqualTo(new LoggedOut(List.of(WEB), Revocation.NOT_ATTEMPTED));
        assertThat(revoked).isEmpty();
        assertThat(config.profiles()).isEmpty();
    }

    @Test
    void also_removes_the_default_copy_of_the_same_login_but_not_other_logins() {
        val config = config();
        webLogin(config, "web", "the-refresh", AstraEnvironment.PROD);
        config.modify((c) -> c.setDefault(WEB));
        webLogin(config, "other", "other-refresh", AstraEnvironment.PROD);

        val result = op(config).execute();

        assertThat(result).isInstanceOfSatisfying(LoggedOut.class, (r) -> {
            assertThat(r.removedProfiles()).containsExactlyInAnyOrder(ProfileName.DEFAULT, WEB);
            assertThat(r.revokedOnServer()).isTrue();
        });
        assertThat(revoked).containsExactly("the-refresh");
        assertThat(config.profiles()).singleElement().satisfies(p -> assertThat(p.nameOrDefault().unwrap()).isEqualTo("other"));
    }

    @Test
    void revokes_the_access_token_when_there_is_no_refresh_token() {
        val config = configWithPartialWebLogin("ASTRA_TOKEN_EXPIRES_AT=" + EXPIRES_AT.getEpochSecond());

        op(config).execute();

        assertThat(revoked).containsExactly(JWT);
        assertThat(config.profiles()).isEmpty();
    }

    @Test
    void still_removes_the_profile_when_the_server_cannot_be_reached() {
        serverDown = true;
        val config = config();
        webLogin(config, "web", "the-refresh", AstraEnvironment.PROD);

        val result = op(config).execute();

        assertThat(result).isEqualTo(new LoggedOut(List.of(WEB), Revocation.FAILED));
        assertThat(config.profiles()).isEmpty();
    }

    @Test
    void leaves_pasted_token_profiles_alone() {
        val config = config();
        config.modify((c) -> c.createProfile(WEB, Fixtures.Token, AstraEnvironment.PROD));

        val result = op(config).execute();

        assertThat(result).isEqualTo(new NotABrowserLogin(WEB));
        assertThat(revoked).isEmpty();
        assertThat(config.profiles()).hasSize(1);
    }

    @Test
    void reports_a_missing_profile() {
        val result = op(config()).execute();

        assertThat(result).isEqualTo(new ProfileNotFound(WEB));
    }

    @Test
    void revokes_the_refresh_token_of_a_login_saved_without_an_expiry() {
        val config = configWithPartialWebLogin("ASTRA_REFRESH_TOKEN=the-refresh");

        op(config).execute();

        assertThat(revoked).containsExactly("the-refresh");
    }

    @Test
    void still_removes_the_profile_when_the_revoke_call_throws_something_unexpected() {
        val config = config();
        webLogin(config, "web", "the-refresh", AstraEnvironment.PROD);

        val result = new LogoutOperation(config, WEB, (grant, token) -> { throw new IllegalArgumentException("bad uri"); }).execute();

        assertThat(result).isEqualTo(new LoggedOut(List.of(WEB), Revocation.FAILED));
        assertThat(config.profiles()).isEmpty();
    }

    @Test
    void mixed_profile_with_pasted_and_session_keys_is_retained_on_logout_of_other() {
        val config = config();
        webLogin(config, "web", "the-refresh", AstraEnvironment.PROD);
        
        config.modify(c -> {
            c.createWebProfile(ProfileName.mkUnsafe("mixed"), SessionToken.mkUnsafe(JWT), RefreshToken.mkUnsafe("the-refresh"), EXPIRES_AT, AstraEnvironment.PROD);
            c.setProfileKey(ProfileName.mkUnsafe("mixed"), AstraConfig.TOKEN_KEY, Fixtures.Token.unsafeUnwrap());
        });

        val result = op(config).execute();

        assertThat(result).isEqualTo(new LoggedOut(List.of(WEB), Revocation.REVOKED));
        assertThat(config.profiles()).hasSize(1);
        assertThat(config.profiles().getFirst().nameOrDefault().unwrap()).isEqualTo("mixed");
    }

    @Test
    void mixed_profile_itself_cannot_be_logged_out() {
        val config = config();
        config.modify(c -> {
            c.createWebProfile(ProfileName.mkUnsafe("mixed"), SessionToken.mkUnsafe(JWT), RefreshToken.mkUnsafe("the-refresh"), EXPIRES_AT, AstraEnvironment.PROD);
            c.setProfileKey(ProfileName.mkUnsafe("mixed"), AstraConfig.TOKEN_KEY, Fixtures.Token.unsafeUnwrap());
        });

        val result = new LogoutOperation(config, ProfileName.mkUnsafe("mixed"), revokeCall).execute();

        assertThat(result).isEqualTo(new NotABrowserLogin(ProfileName.mkUnsafe("mixed")));
        assertThat(config.profiles()).hasSize(1);
    }
}
