package com.dtsx.astra.cli.unit.operations;

import com.dtsx.astra.cli.core.config.AstraConfig;
import com.dtsx.astra.cli.core.config.ProfileName;
import com.dtsx.astra.cli.core.exceptions.AstraCliException;
import com.dtsx.astra.cli.core.models.AstraToken;
import com.dtsx.astra.cli.operations.LogoutOperation;
import com.dtsx.astra.cli.core.config.AstraConfig.LoginGrant;
import com.dtsx.astra.cli.operations.LogoutOperation.AstraCsRevokeCall;
import com.dtsx.astra.cli.operations.LogoutOperation.AstraCsSkip;
import com.dtsx.astra.cli.operations.LogoutOperation.LoggedOut;
import com.dtsx.astra.cli.operations.LogoutOperation.Revocation;
import com.dtsx.astra.cli.operations.LogoutOperation.NotABrowserLogin;
import com.dtsx.astra.cli.operations.LogoutOperation.ProfileNotFound;
import com.dtsx.astra.cli.operations.config.ConfigGetOperation;
import com.dtsx.astra.cli.operations.config.ConfigGetOperation.GetConfigRequest;
import com.dtsx.astra.cli.operations.config.ConfigGetOperation.SpecificKeyValue;
import com.dtsx.astra.cli.testlib.Fixtures;
import com.dtsx.astra.cli.testlib.extensions.context.TestCliContext;
import com.dtsx.astra.cli.testlib.extensions.context.UseTestCtx;
import com.dtsx.astra.sdk.utils.AstraEnvironment;
import lombok.val;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.function.BiConsumer;

import static com.dtsx.astra.cli.core.output.ExitCode.IO_ISSUE;
import static org.assertj.core.api.Assertions.assertThat;

public class LogoutOperationTest {
    private static final String JWT = "eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJ4In0.c2lnbmF0dXJl";
    private static final Instant NOW = Instant.ofEpochSecond(1_900_000_000L);
    private static final Instant EXPIRES_AT = Instant.ofEpochSecond(2_000_000_000L);
    private static final ProfileName WEB = ProfileName.mkUnsafe("web");

    @UseTestCtx(fs = "jimfs")
    private TestCliContext ctx;

    private static final String REVOKE_ENDPOINT = "https://auth.example/session-service/v2/oauth/revoke";

    private final List<String> revoked = new ArrayList<>();
    private final List<String> revokedEndpoints = new ArrayList<>();
    private boolean serverDown = false;

    private final List<String> events = new ArrayList<>();
    private final List<String> astraCsRevoked = new ArrayList<>();
    private final List<AstraEnvironment> astraCsEnvs = new ArrayList<>();
    private final List<String> astraCsBearers = new ArrayList<>();
    private boolean devopsDown = false;

    private final BiConsumer<LoginGrant, String> revokeCall = (grant, token) -> {
        events.add("session-service");
        if (serverDown) {
            throw new AstraCliException(IO_ISSUE, "down");
        }
        revokedEndpoints.add(grant.revokeEndpoint().orElseThrow());
        revoked.add(token);
    };

    private final AstraCsRevokeCall astraCsRevokeCall = (env, accessToken, clientId) -> {
        events.add("devops");
        if (devopsDown) {
            throw new IllegalStateException("devops down");
        }
        astraCsEnvs.add(env);
        astraCsBearers.add(accessToken);
        astraCsRevoked.add(clientId);
    };

    private LogoutOperation op(AstraConfig config) {
        return new LogoutOperation(config, WEB, revokeCall, astraCsRevokeCall, () -> NOW);
    }

    private static String jwtWith(String claimsJson) {
        return "eyJhbGciOiJSUzI1NiJ9." + Base64.getUrlEncoder().withoutPadding().encodeToString(claimsJson.getBytes(StandardCharsets.UTF_8)) + ".c2lnbmF0dXJl";
    }

    private AstraConfig config() {
        return AstraConfig.readAstraConfigFile(ctx.get(), null, true);
    }

    private void webLogin(AstraConfig config, String name, String refresh, AstraEnvironment env) {
        webLogin(config, name, refresh, env, JWT);
    }

    private void webLogin(AstraConfig config, String name, String refresh, AstraEnvironment env, String accessToken) {
        webLoginWithoutGrant(config, name, refresh, env, accessToken);
        config.modify((c) -> c.setLoginGrant(ProfileName.mkUnsafe(name), new LoginGrant(
            Optional.empty(), Optional.empty(), Optional.empty(), List.of(),
            "https://auth.example/session-service/v2/oauth/authorize", "https://auth.example/session-service/v2/oauth/token", Optional.of(REVOKE_ENDPOINT)
        )));
    }

    private void webLoginWithoutGrant(AstraConfig config, String name, String refresh, AstraEnvironment env) {
        webLoginWithoutGrant(config, name, refresh, env, JWT);
    }

    private void webLoginWithoutGrant(AstraConfig config, String name, String refresh, AstraEnvironment env, String accessToken) {
        config.modify((c) -> c.createWebProfile(ProfileName.mkUnsafe(name), AstraToken.parse(accessToken).getRight(), refresh, EXPIRES_AT, env));
    }

    @Test
    void revokes_the_refresh_token_at_the_stored_endpoint_then_removes_the_profile() {
        val config = config();
        webLogin(config, "web", "the-refresh", AstraEnvironment.DEV);

        val result = op(config).execute();

        assertThat(result).isEqualTo(new LoggedOut(List.of(WEB), Revocation.REVOKED, Revocation.REVOKED, AstraCsSkip.NONE));
        assertThat(revoked).containsExactly("the-refresh");
        assertThat(revokedEndpoints).containsExactly(REVOKE_ENDPOINT);
        assertThat(config.profiles()).isEmpty();
    }

    @Test
    void does_not_call_any_server_when_no_revocation_endpoint_is_stored_and_says_so() {
        val config = config();
        webLoginWithoutGrant(config, "web", "the-refresh", AstraEnvironment.PROD);

        val result = op(config).execute();

        assertThat(result).isEqualTo(new LoggedOut(List.of(WEB), Revocation.NOT_ATTEMPTED, Revocation.REVOKED, AstraCsSkip.NONE));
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
        val config = config();
        webLogin(config, "web", null, AstraEnvironment.PROD);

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

        assertThat(result).isEqualTo(new LoggedOut(List.of(WEB), Revocation.FAILED, Revocation.REVOKED, AstraCsSkip.NONE));
        assertThat(config.profiles()).isEmpty();
    }

    @Test
    void destroys_the_linked_astracs_token_with_the_profile_env_and_access_token_before_the_session_revoke() {
        val config = config();
        webLogin(config, "web", "the-refresh", AstraEnvironment.DEV, jwtWith("{\"sub\":\"client-123\"}"));

        val result = op(config).execute();

        assertThat(result).isEqualTo(new LoggedOut(List.of(WEB), Revocation.REVOKED, Revocation.REVOKED, AstraCsSkip.NONE));
        assertThat(astraCsRevoked).containsExactly("client-123");
        assertThat(astraCsEnvs).containsExactly(AstraEnvironment.DEV);
        assertThat(astraCsBearers).containsExactly(jwtWith("{\"sub\":\"client-123\"}"));
        assertThat(events).containsExactly("devops", "session-service");
        assertThat(config.profiles()).isEmpty();
    }

    @Test
    void reports_a_devops_failure_separately_and_still_revokes_the_session_and_cleans_up() {
        devopsDown = true;
        val config = config();
        webLogin(config, "web", "the-refresh", AstraEnvironment.PROD, jwtWith("{\"sub\":\"client-123\"}"));

        val result = op(config).execute();

        assertThat(result).isEqualTo(new LoggedOut(List.of(WEB), Revocation.REVOKED, Revocation.FAILED, AstraCsSkip.NONE));
        assertThat(((LoggedOut) result).revokedOnServer()).isTrue();
        assertThat(events).containsExactly("devops", "session-service");
        assertThat(revoked).containsExactly("the-refresh");
        assertThat(config.profiles()).isEmpty();
    }

    @Test
    void reports_both_failures_and_still_cleans_up() {
        devopsDown = true;
        serverDown = true;
        val config = config();
        webLogin(config, "web", "the-refresh", AstraEnvironment.PROD, jwtWith("{\"sub\":\"client-123\"}"));

        val result = op(config).execute();

        assertThat(result).isEqualTo(new LoggedOut(List.of(WEB), Revocation.FAILED, Revocation.FAILED, AstraCsSkip.NONE));
        assertThat(((LoggedOut) result).revokedOnServer()).isFalse();
        assertThat(config.profiles()).isEmpty();
    }

    @Test
    void destroys_the_astracs_token_even_when_the_session_revoke_fails() {
        serverDown = true;
        val config = config();
        webLogin(config, "web", "the-refresh", AstraEnvironment.PROD, jwtWith("{\"sub\":\"client-123\"}"));

        val result = op(config).execute();

        assertThat(result).isEqualTo(new LoggedOut(List.of(WEB), Revocation.FAILED, Revocation.REVOKED, AstraCsSkip.NONE));
        assertThat(((LoggedOut) result).revokedOnServer()).isTrue();
        assertThat(config.profiles()).isEmpty();
    }

    @Test
    void skips_the_devops_call_when_the_login_has_no_linked_astracs_token() {
        for (val sub : List.of("unminted_cli", "")) {
            val config = config();
            webLogin(config, "web", "the-refresh", AstraEnvironment.PROD, jwtWith("{\"sub\":\"" + sub + "\"}"));

            val result = op(config).execute();

            assertThat(result).isEqualTo(new LoggedOut(List.of(WEB), Revocation.REVOKED, Revocation.NOT_ATTEMPTED, AstraCsSkip.NO_LINKED_TOKEN));
            assertThat(astraCsRevoked).isEmpty();
            assertThat(revoked).containsExactly("the-refresh");
            assertThat(config.profiles()).isEmpty();
            revoked.clear();
        }
    }

    @Test
    void skips_the_devops_call_when_the_access_token_has_no_readable_sub() {
        val config = config();
        webLogin(config, "web", "the-refresh", AstraEnvironment.PROD, jwtWith("{\"aud\":\"x\"}"));

        val result = op(config).execute();

        assertThat(result).isEqualTo(new LoggedOut(List.of(WEB), Revocation.REVOKED, Revocation.NOT_ATTEMPTED, AstraCsSkip.UNREADABLE_ACCESS_TOKEN));
        assertThat(astraCsRevoked).isEmpty();
        assertThat(config.profiles()).isEmpty();
    }

    @Test
    void skips_the_devops_call_when_the_access_token_has_expired_and_still_cleans_up() {
        val config = config();
        webLogin(config, "web", "the-refresh", AstraEnvironment.PROD, jwtWith("{\"sub\":\"client-123\",\"exp\":" + (NOW.getEpochSecond() - 1) + "}"));

        val result = op(config).execute();

        assertThat(result).isEqualTo(new LoggedOut(List.of(WEB), Revocation.REVOKED, Revocation.NOT_ATTEMPTED, AstraCsSkip.ACCESS_TOKEN_EXPIRED));
        assertThat(astraCsRevoked).isEmpty();
        assertThat(revoked).containsExactly("the-refresh");
        assertThat(config.profiles()).isEmpty();
    }

    @Test
    void still_calls_devops_when_there_is_no_session_revocation_endpoint() {
        val config = config();
        webLoginWithoutGrant(config, "web", "the-refresh", AstraEnvironment.PROD, jwtWith("{\"sub\":\"client-123\"}"));

        val result = op(config).execute();

        assertThat(result).isEqualTo(new LoggedOut(List.of(WEB), Revocation.NOT_ATTEMPTED, Revocation.REVOKED, AstraCsSkip.NONE));
        assertThat(((LoggedOut) result).revokedOnServer()).isTrue();
        assertThat(astraCsRevoked).containsExactly("client-123");
        assertThat(config.profiles()).isEmpty();
    }

    @Test
    void leaves_pasted_token_profiles_alone() {
        val config = config();
        config.modify((c) -> c.createProfile(WEB, Fixtures.Token, AstraEnvironment.PROD));

        val result = op(config).execute();

        assertThat(result).isEqualTo(new NotABrowserLogin(WEB));
        assertThat(revoked).isEmpty();
        assertThat(astraCsRevoked).isEmpty();
        assertThat(config.profiles()).hasSize(1);
    }

    @Test
    void reports_a_missing_profile() {
        val result = op(config()).execute();

        assertThat(result).isEqualTo(new ProfileNotFound(WEB));
    }

    @Test
    void config_get_can_still_read_the_token_of_a_session_profile_by_key() {
        val config = config();
        webLogin(config, "web", "the-refresh", AstraEnvironment.PROD);

        val result = new ConfigGetOperation(config, new GetConfigRequest("web", Optional.of(AstraConfig.SESSION_TOKEN_KEY))).execute();

        assertThat(result).isEqualTo(new SpecificKeyValue(JWT));
    }
}
