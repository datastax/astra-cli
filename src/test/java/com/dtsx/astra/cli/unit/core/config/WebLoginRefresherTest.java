package com.dtsx.astra.cli.unit.core.config;

import com.dtsx.astra.cli.core.config.AstraConfig;
import com.dtsx.astra.cli.core.config.ProfileName;
import com.dtsx.astra.cli.core.config.WebLoginRefresher;
import com.dtsx.astra.cli.core.credentials.CredentialStorageFactory;
import com.dtsx.astra.cli.core.credentials.CredentialStorageManager;
import com.dtsx.astra.cli.core.exceptions.AstraCliException;
import com.dtsx.astra.cli.core.models.AstraToken;
import com.dtsx.astra.cli.testlib.extensions.context.TestCliContext;
import com.dtsx.astra.cli.testlib.extensions.context.UseTestCtx;
import com.dtsx.astra.cli.utils.WebLoginClient.AccessToken;
import com.dtsx.astra.sdk.utils.AstraEnvironment;
import lombok.val;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static com.dtsx.astra.cli.core.output.ExitCode.INVALID_TOKEN;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class WebLoginRefresherTest {
    private static final String OLD_JWT = "eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJ4In0.b2xkc2ln";
    private static final String NEW_JWT = "eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJ5In0.bmV3c2ln";
    private static final Instant NOW = Instant.ofEpochSecond(1_000_000_000L);
    private static final ProfileName WEB = ProfileName.mkUnsafe("web");

    @UseTestCtx(fs = "jimfs")
    private TestCliContext ctx;

    private final Map<String, String> secrets = new HashMap<>();
    private final List<String> refreshCalls = new ArrayList<>();
    private final List<AstraEnvironment> refreshEnvs = new ArrayList<>();
    private Function<String, AccessToken> server = (_) -> new AccessToken(NEW_JWT, 900, "new-refresh");

    @BeforeEach
    void useInMemoryKeychain() {
        CredentialStorageFactory.setOverrideForTest(new CredentialStorageManager() {
            @Override public boolean store(String service, String account, String secret) { secrets.put(account, secret); return true; }
            @Override public String retrieve(String service, String account) { return secrets.get(account); }
            @Override public boolean delete(String service, String account) { return secrets.remove(account) != null; }
            @Override public String name() { return "in-memory"; }
        });
    }

    @AfterEach
    void clearOverride() {
        CredentialStorageFactory.clearOverrideForTest();
    }

    private AstraConfig configWithLoginExpiringAt(Instant expiresAt) {
        return configWithLoginExpiringAt(expiresAt, AstraEnvironment.PROD);
    }

    private AstraConfig configWithLoginExpiringAt(Instant expiresAt, AstraEnvironment env) {
        val config = AstraConfig.readAstraConfigFile(ctx.get(), null, true);
        config.modify((c) -> c.createWebProfile(WEB, AstraToken.parse(OLD_JWT).getRight(), "old-refresh", expiresAt, env));
        return config;
    }

    private WebLoginRefresher refresher() {
        return new WebLoginRefresher(ctx.get(), (env, refreshToken) -> {
            refreshEnvs.add(env);
            refreshCalls.add(refreshToken);
            return server.apply(refreshToken);
        }, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @Test
    void a_token_that_is_not_close_to_expiring_is_left_alone() {
        val config = configWithLoginExpiringAt(NOW.plusSeconds(600));

        refresher().refreshIfNeeded(config, WEB);

        assertThat(refreshCalls).isEmpty();
        assertThat(secrets).containsEntry("web.ASTRA_SESSION_TOKEN", OLD_JWT);
    }

    @Test
    void profiles_without_a_browser_login_are_left_alone() {
        val config = AstraConfig.readAstraConfigFile(ctx.get(), null, true);
        config.modify((c) -> c.createProfile(WEB, AstraToken.parse(OLD_JWT).getRight(), AstraEnvironment.PROD));

        refresher().refreshIfNeeded(config, WEB);

        assertThat(refreshCalls).isEmpty();
    }

    @Test
    void a_token_about_to_expire_is_renewed_and_the_rotated_refresh_token_is_stored() {
        val config = configWithLoginExpiringAt(NOW.plusSeconds(30));

        refresher().refreshIfNeeded(config, WEB);

        assertThat(refreshCalls).containsExactly("old-refresh");
        assertThat(secrets)
            .containsEntry("web.ASTRA_SESSION_TOKEN", NEW_JWT)
            .containsEntry("web.ASTRA_REFRESH_TOKEN", "new-refresh");
        assertThat(config.lookupWebLogin(WEB)).hasValueSatisfying(l -> assertThat(l.expiresAt()).isEqualTo(NOW.plusSeconds(900)));
        assertThat(config.profiles()).singleElement().satisfies(p -> assertThat(p.token().unsafeUnwrap()).isEqualTo(NEW_JWT));
    }

    @Test
    void the_old_refresh_token_is_kept_when_the_server_does_not_rotate_it() {
        server = (_) -> new AccessToken(NEW_JWT, 900, null);
        val config = configWithLoginExpiringAt(NOW.minusSeconds(5));

        refresher().refreshIfNeeded(config, WEB);

        assertThat(secrets).containsEntry("web.ASTRA_REFRESH_TOKEN", "old-refresh");
    }

    @Test
    void a_process_that_waited_for_the_lock_reuses_the_refresh_of_the_other_one() {
        val stale = configWithLoginExpiringAt(NOW.plusSeconds(30));
        val other = AstraConfig.readAstraConfigFile(ctx.get(), null, false);

        refresher().refreshIfNeeded(other, WEB);
        refresher().refreshIfNeeded(stale, WEB); // still thinks the token is due, but the file says otherwise

        assertThat(refreshCalls).hasSize(1);
        assertThat(stale.profiles()).singleElement().satisfies(p -> assertThat(p.token().unsafeUnwrap()).isEqualTo(NEW_JWT));
    }

    @Test
    void every_profile_sharing_the_refresh_token_is_updated_so_none_replays_a_used_one() {
        val config = configWithLoginExpiringAt(NOW.plusSeconds(30));
        config.modify((c) -> c.setDefault(WEB));

        refresher().refreshIfNeeded(config, WEB);

        assertThat(secrets)
            .containsEntry("default.ASTRA_REFRESH_TOKEN", "new-refresh")
            .containsEntry("default.ASTRA_SESSION_TOKEN", NEW_JWT);

        refresher().refreshIfNeeded(config, ProfileName.DEFAULT);
        assertThat(refreshCalls).hasSize(1);
    }

    @Test
    void a_failed_refresh_is_ignored_while_the_current_token_is_still_valid() {
        server = (_) -> { throw new AstraCliException(INVALID_TOKEN, "nope"); };
        val config = configWithLoginExpiringAt(NOW.plusSeconds(30));

        refresher().refreshIfNeeded(config, WEB);

        assertThat(secrets).containsEntry("web.ASTRA_SESSION_TOKEN", OLD_JWT).containsEntry("web.ASTRA_REFRESH_TOKEN", "old-refresh");
    }

    @Test
    void a_failed_refresh_of_an_expired_token_tells_the_user_to_log_in_again() {
        server = (_) -> { throw new AstraCliException(INVALID_TOKEN, "Login failed: invalid_grant."); };
        val config = configWithLoginExpiringAt(NOW.minusSeconds(5));

        assertThatThrownBy(() -> refresher().refreshIfNeeded(config, WEB))
            .isInstanceOf(AstraCliException.class)
            .hasMessageContaining("has expired")
            .satisfies(e -> assertThat(((AstraCliException) e).code()).isEqualTo(INVALID_TOKEN))
            .satisfies(e -> assertThat(e.getMessage()).doesNotContain("old-refresh").doesNotContain(OLD_JWT));
    }
}
