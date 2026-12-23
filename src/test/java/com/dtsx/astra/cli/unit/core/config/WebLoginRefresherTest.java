package com.dtsx.astra.cli.unit.core.config;

import com.dtsx.astra.cli.core.models.RefreshToken;
import com.dtsx.astra.cli.core.models.SessionToken;
import com.dtsx.astra.cli.core.config.AstraConfig;
import com.dtsx.astra.cli.core.config.ProfileName;
import com.dtsx.astra.cli.core.config.WebLoginRefresher;
import com.dtsx.astra.cli.core.exceptions.AstraCliException;
import com.dtsx.astra.cli.core.exceptions.internal.config.AstraConfigFileException;
import com.dtsx.astra.cli.testlib.Fixtures;
import com.dtsx.astra.cli.testlib.extensions.context.TestCliContext;
import com.dtsx.astra.cli.testlib.extensions.context.UseTestCtx;
import com.dtsx.astra.cli.unit.utils.JwtUtilsTest;
import com.dtsx.astra.cli.gateways.weblogin.WebLoginGateway.AccessToken;
import com.dtsx.astra.cli.gateways.weblogin.WebLoginGateway.InvalidGrantException;
import com.dtsx.astra.sdk.utils.AstraEnvironment;
import lombok.SneakyThrows;
import lombok.val;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

import static com.dtsx.astra.cli.core.output.ExitCode.INVALID_TOKEN;
import static com.dtsx.astra.cli.core.output.ExitCode.IO_ISSUE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class WebLoginRefresherTest {
    private static final String OLD_JWT = "eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJ4In0.b2xkc2ln";
    private static final String NEW_JWT = "eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJ5In0.bmV3c2ln";
    private static final Instant NOW = Instant.ofEpochSecond(1_000_000_000L);
    private static final ProfileName WEB = ProfileName.mkUnsafe("web");

    @UseTestCtx(fs = "jimfs")
    private TestCliContext ctx;

    private static AccessToken renewal(String jwt, Number expiresIn, String refreshToken) {
        return new AccessToken(
            SessionToken.mkUnsafe(jwt),
            expiresIn == null ? null : expiresIn.longValue(),
            refreshToken == null ? null : RefreshToken.mkUnsafe(refreshToken)
        );
    }

    private static final String TOKEN_ENDPOINT = "https://auth.example/session-service/v2/oauth/token";

    private final List<String> refreshCalls = new ArrayList<>();
    private final List<String> refreshEndpoints = new ArrayList<>();
    private Function<String, AccessToken> server = (_) -> renewal(NEW_JWT, 900L, "new-refresh");

    private AstraConfig configWithLoginExpiringAt(Instant expiresAt) {
        val config = configWithoutGrantExpiringAt(expiresAt);
        config.modify((c) -> c.setLoginGrant(WEB, new AstraConfig.LoginGrant(
            Optional.empty(), List.of(), Optional.empty(), List.of(),
            "https://auth.example/session-service/v2/oauth/authorize", TOKEN_ENDPOINT, Optional.empty()
        )));
        return config;
    }

    private AstraConfig configWithoutGrantExpiringAt(Instant expiresAt) {
        val config = AstraConfig.readAstraConfigFile(ctx.get(), null, true);
        config.modify((c) -> c.createWebProfile(WEB, SessionToken.mkUnsafe(OLD_JWT), RefreshToken.mkUnsafe("old-refresh"), expiresAt, AstraEnvironment.PROD));
        return config;
    }

    private WebLoginRefresher refresher() {
        return new WebLoginRefresher(ctx.get(), (tokenEndpoint, sent) -> {
            val refreshToken = sent.unsafeUnwrap();
            refreshEndpoints.add(tokenEndpoint);
            refreshCalls.add(refreshToken);
            return server.apply(refreshToken);
        }, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @Test
    void a_token_that_is_not_close_to_expiring_is_left_alone() {
        val config = configWithLoginExpiringAt(NOW.plusSeconds(600));

        refresher().refreshIfNeeded(config, WEB);

        assertThat(refreshCalls).isEmpty();
        assertThat(config.lookupSection("web").flatMap(s -> s.lookupKey(AstraConfig.SESSION_TOKEN_KEY))).hasValue(OLD_JWT);
    }

    @Test
    void profiles_without_a_browser_login_are_left_alone() {
        val config = AstraConfig.readAstraConfigFile(ctx.get(), null, true);
        config.modify((c) -> c.createProfile(WEB, Fixtures.Token, AstraEnvironment.PROD));

        refresher().refreshIfNeeded(config, WEB);

        assertThat(refreshCalls).isEmpty();
    }

    @Test
    void a_token_about_to_expire_is_renewed_and_the_rotated_refresh_token_is_stored() {
        val config = configWithLoginExpiringAt(NOW.plusSeconds(30));

        refresher().refreshIfNeeded(config, WEB);

        assertThat(refreshCalls).containsExactly("old-refresh");
        assertThat(refreshEndpoints).containsExactly(TOKEN_ENDPOINT);
        assertThat(config.lookupSection("web").flatMap(s -> s.lookupKey(AstraConfig.SESSION_TOKEN_KEY))).hasValue(NEW_JWT);
        assertThat(config.lookupSection("web").flatMap(s -> s.lookupKey(AstraConfig.REFRESH_TOKEN_KEY))).hasValue("new-refresh");
        assertThat(config.lookupWebLogin(WEB)).hasValueSatisfying(l -> assertThat(l.expiresAt()).isEqualTo(NOW.plusSeconds(900)));
        assertThat(config.profiles()).singleElement().satisfies(p -> assertThat(p.token().unsafeUnwrap()).isEqualTo(NEW_JWT));
    }

    @Test
    void the_old_refresh_token_is_kept_when_the_server_does_not_rotate_it() {
        server = (_) -> renewal(NEW_JWT, 900L, null);
        val config = configWithLoginExpiringAt(NOW.minusSeconds(5));

        refresher().refreshIfNeeded(config, WEB);

        assertThat(config.lookupSection("web").flatMap(s -> s.lookupKey(AstraConfig.REFRESH_TOKEN_KEY))).hasValue("old-refresh");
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

        assertThat(config.lookupSection("default").flatMap(s -> s.lookupKey(AstraConfig.REFRESH_TOKEN_KEY))).hasValue("new-refresh");
        assertThat(config.lookupSection("default").flatMap(s -> s.lookupKey(AstraConfig.SESSION_TOKEN_KEY))).hasValue(NEW_JWT);

        refresher().refreshIfNeeded(config, ProfileName.DEFAULT);
        assertThat(refreshCalls).hasSize(1);
    }

    @Test
    void a_failed_refresh_is_ignored_while_the_current_token_is_still_valid() {
        server = (_) -> { throw new AstraCliException(INVALID_TOKEN, "nope"); };
        val config = configWithLoginExpiringAt(NOW.plusSeconds(30));

        refresher().refreshIfNeeded(config, WEB);

        assertThat(config.lookupSection("web").flatMap(s -> s.lookupKey(AstraConfig.SESSION_TOKEN_KEY))).hasValue(OLD_JWT);
        assertThat(config.lookupSection("web").flatMap(s -> s.lookupKey(AstraConfig.REFRESH_TOKEN_KEY))).hasValue("old-refresh");
    }

    @Test
    void a_renewal_without_expires_in_is_retried_later_and_not_on_every_command() {
        server = (_) -> renewal(NEW_JWT, null, "new-refresh");
        val config = configWithLoginExpiringAt(NOW.plusSeconds(30));

        refresher().refreshIfNeeded(config, WEB);
        refresher().refreshIfNeeded(config, WEB);

        assertThat(refreshCalls).hasSize(1);
        assertThat(config.lookupWebLogin(WEB)).hasValueSatisfying(l -> assertThat(l.expiresAt()).isEqualTo(NOW.plus(WebLoginRefresher.FALLBACK_LIFETIME)));
    }

    @Test
    void a_renewed_expiry_never_outlasts_the_exp_of_the_new_token() {
        val jwt = JwtUtilsTest.jwtWithPayload("{\"exp\":" + NOW.plusSeconds(300).getEpochSecond() + "}");
        server = (_) -> renewal(jwt, null, "new-refresh");
        val config = configWithLoginExpiringAt(NOW.plusSeconds(30));

        refresher().refreshIfNeeded(config, WEB);

        assertThat(config.lookupWebLogin(WEB)).hasValueSatisfying(l -> assertThat(l.expiresAt()).isEqualTo(NOW.plusSeconds(300)));
    }

    @Test
    void a_renewed_expiry_from_expires_in_is_also_capped_at_the_exp_of_the_new_token() {
        val jwt = JwtUtilsTest.jwtWithPayload("{\"exp\":" + NOW.plusSeconds(300).getEpochSecond() + "}");
        server = (_) -> renewal(jwt, 900L, "new-refresh");
        val config = configWithLoginExpiringAt(NOW.plusSeconds(30));

        refresher().refreshIfNeeded(config, WEB);

        assertThat(config.lookupWebLogin(WEB)).hasValueSatisfying(l -> assertThat(l.expiresAt()).isEqualTo(NOW.plusSeconds(300)));
    }

    @Test
    void a_larger_margin_renews_a_token_the_default_margin_would_leave_alone() {
        val config = configWithLoginExpiringAt(NOW.plusSeconds(300));

        refresher().refreshIfNeeded(config, WEB);
        assertThat(refreshCalls).isEmpty();

        refresher().refreshIfNeeded(config, WEB, Duration.ofMinutes(10));
        assertThat(refreshCalls).containsExactly("old-refresh");
    }

    @Test
    void a_login_without_a_stored_token_endpoint_is_not_sent_anywhere_and_keeps_a_valid_token() {
        val config = configWithoutGrantExpiringAt(NOW.plusSeconds(30));

        refresher().refreshIfNeeded(config, WEB);

        assertThat(refreshCalls).isEmpty();
        assertThat(config.lookupSection("web").flatMap(s -> s.lookupKey(AstraConfig.SESSION_TOKEN_KEY))).hasValue(OLD_JWT);
    }

    @Test
    void an_expired_login_without_a_stored_token_endpoint_tells_the_user_to_log_in_again() {
        val config = configWithoutGrantExpiringAt(NOW.minusSeconds(5));

        assertThatThrownBy(() -> refresher().refreshIfNeeded(config, WEB))
            .isInstanceOf(AstraCliException.class)
            .hasMessageContaining("has expired");
        assertThat(refreshCalls).isEmpty();
    }

    @Test
    void a_failed_refresh_of_an_expired_token_tells_the_user_to_log_in_again() {
        server = (_) -> { throw new AstraCliException(INVALID_TOKEN, "Your login has expired or was revoked. Run 'astra config login' to log in again."); };
        val config = configWithLoginExpiringAt(NOW.minusSeconds(5));

        assertThatThrownBy(() -> refresher().refreshIfNeeded(config, WEB))
            .isInstanceOf(AstraCliException.class)
            .hasMessageContaining("has expired")
            .satisfies(e -> assertThat(((AstraCliException) e).code()).isEqualTo(INVALID_TOKEN))
            .satisfies(e -> assertThat(e.getMessage()).doesNotContain("old-refresh").doesNotContain(OLD_JWT));
    }

    @Test
    void a_network_failure_with_an_expired_token_says_why_the_login_could_not_be_renewed() {
        server = (_) -> { throw new AstraCliException(IO_ISSUE, "@|bold,red Error: Could not reach the login server.|@"); };
        val config = configWithLoginExpiringAt(NOW.minusSeconds(5));

        assertThatThrownBy(() -> refresher().refreshIfNeeded(config, WEB))
            .isInstanceOf(AstraCliException.class)
            .hasMessageContaining("could not be renewed")
            .hasMessageContaining("Could not reach the login server.")
            .satisfies(e -> assertThat(e.getMessage()).doesNotContain("Error: Could not reach")); // the cause is quoted without its own markup
    }

    @Test
    void invalid_grant_while_token_is_still_valid_tells_the_user_to_log_in_again() {
        server = (_) -> { throw new InvalidGrantException("Your login has expired or was revoked. Run 'astra config login' to log in again."); };
        val config = configWithLoginExpiringAt(NOW.plusSeconds(30)); // about to expire (within margin), but still valid

        assertThatThrownBy(() -> refresher().refreshIfNeeded(config, WEB))
            .isInstanceOf(AstraCliException.class)
            .hasMessageContaining("has expired")
            .satisfies(e -> assertThat(((AstraCliException) e).code()).isEqualTo(INVALID_TOKEN));
    }

    @Test
    void a_second_refresher_with_a_stale_config_skips_after_reloading() {
        // Both refreshers see an expired token; one acquires the lock first and refreshes.
        // The second one, still holding a stale config view, re-reads the file after the lock
        // and finds the token no longer due, so it skips and uses the already-refreshed token.
        val configA = configWithLoginExpiringAt(NOW.plusSeconds(30));
        val configB = AstraConfig.readAstraConfigFile(ctx.get(), null, false);

        refresher().refreshIfNeeded(configA, WEB);
        refresher().refreshIfNeeded(configB, WEB);

        assertThat(refreshCalls).hasSize(1); // only one actual refresh call
        assertThat(configB.lookupSection("web").flatMap(s -> s.lookupKey(AstraConfig.SESSION_TOKEN_KEY))).hasValue(NEW_JWT);
        assertThat(configB.lookupSection("web").flatMap(s -> s.lookupKey(AstraConfig.REFRESH_TOKEN_KEY))).hasValue("new-refresh");
    }

    @Test
    void a_profile_deleted_by_another_process_is_not_refreshed_and_does_not_fail() {
        val stale = configWithLoginExpiringAt(NOW.plusSeconds(30));
        val other = AstraConfig.readAstraConfigFile(ctx.get(), null, false);
        other.modify((c) -> c.deleteProfile(WEB));

        refresher().refreshIfNeeded(stale, WEB);

        assertThat(refreshCalls).isEmpty();
        assertThat(stale.lookupProfile(WEB)).isEmpty();
    }

    @Test
    void a_failure_to_save_the_renewed_tokens_is_reported_even_while_the_old_token_is_valid() {
        val config = configWithLoginExpiringAt(NOW.plusSeconds(30));
        server = (_) -> {
            deleteConfigFile(config);
            return renewal(NEW_JWT, 900L, "new-refresh");
        };

        assertThatThrownBy(() -> refresher().refreshIfNeeded(config, WEB))
            .isInstanceOf(AstraConfigFileException.class);
        assertThat(refreshCalls).hasSize(1);
    }

    @Test
    void a_refused_token_is_renewed_even_though_it_is_not_close_to_expiring() {
        val config = configWithLoginExpiringAt(NOW.plusSeconds(600));

        refresher().refreshNow(config, WEB, SessionToken.mkUnsafe(OLD_JWT));

        assertThat(refreshCalls).containsExactly("old-refresh");
        assertThat(config.lookupSection("web").flatMap(s -> s.lookupKey(AstraConfig.SESSION_TOKEN_KEY))).hasValue(NEW_JWT);
        assertThat(config.lookupSection("web").flatMap(s -> s.lookupKey(AstraConfig.REFRESH_TOKEN_KEY))).hasValue("new-refresh");
    }

    @Test
    void a_refused_token_that_another_process_already_replaced_is_not_renewed_again() {
        val stale = configWithLoginExpiringAt(NOW.plusSeconds(600));
        val other = AstraConfig.readAstraConfigFile(ctx.get(), null, false);

        refresher().refreshNow(other, WEB, SessionToken.mkUnsafe(OLD_JWT));
        refresher().refreshNow(stale, WEB, SessionToken.mkUnsafe(OLD_JWT));

        assertThat(refreshCalls).hasSize(1);
        assertThat(stale.profiles()).singleElement().satisfies(p -> assertThat(p.token().unsafeUnwrap()).isEqualTo(NEW_JWT));
    }

    @Test
    void a_refused_token_of_a_profile_without_a_browser_login_is_left_alone() {
        val config = AstraConfig.readAstraConfigFile(ctx.get(), null, true);
        config.modify((c) -> c.createProfile(WEB, Fixtures.Token, AstraEnvironment.PROD));

        refresher().refreshNow(config, WEB, Fixtures.Token);

        assertThat(refreshCalls).isEmpty();
    }

    @Test
    void a_rejected_refresh_token_on_a_forced_renewal_tells_the_user_to_log_in_again() {
        server = (_) -> { throw new InvalidGrantException("revoked"); };
        val config = configWithLoginExpiringAt(NOW.plusSeconds(600));

        assertThatThrownBy(() -> refresher().refreshNow(config, WEB, SessionToken.mkUnsafe(OLD_JWT)))
            .isInstanceOf(AstraCliException.class)
            .hasMessageContaining("has expired");
    }

    @SneakyThrows
    private static void deleteConfigFile(AstraConfig config) {
        Files.delete(config.backingFile());
    }
}
