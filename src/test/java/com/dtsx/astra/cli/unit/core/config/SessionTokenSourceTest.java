package com.dtsx.astra.cli.unit.core.config;

import com.dtsx.astra.cli.core.models.RefreshToken;
import com.dtsx.astra.cli.core.models.SessionToken;
import com.dtsx.astra.cli.core.config.AstraConfig;
import com.dtsx.astra.cli.core.config.ProfileName;
import com.dtsx.astra.cli.core.config.SessionTokenSource;
import com.dtsx.astra.cli.core.config.TokenSource;
import com.dtsx.astra.cli.core.config.WebLoginRefresher;
import com.dtsx.astra.cli.core.exceptions.AstraCliException;
import com.dtsx.astra.cli.gateways.GatewayProviderImpl;
import com.dtsx.astra.cli.testlib.Fixtures;
import com.dtsx.astra.cli.testlib.extensions.context.TestCliContext;
import com.dtsx.astra.cli.testlib.extensions.context.UseTestCtx;
import com.dtsx.astra.cli.unit.utils.JwtUtilsTest;
import com.dtsx.astra.cli.gateways.weblogin.WebLoginGateway.AccessToken;
import com.dtsx.astra.sdk.utils.AstraEnvironment;
import lombok.val;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

import static com.dtsx.astra.cli.core.output.ExitCode.INVALID_TOKEN;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class SessionTokenSourceTest {
    private static final Instant START = Instant.ofEpochSecond(1_000_000_000L);
    private static final ProfileName WEB = ProfileName.mkUnsafe("web");
    private static final String TOKEN_ENDPOINT = "https://auth.example/session-service/v2/oauth/token";

    private static final String OLD_JWT = jwtExpiringAt(START.plusSeconds(300));
    private static final String NEW_JWT = jwtExpiringAt(START.plusSeconds(3600));
    private static final String NEWEST_JWT = jwtExpiringAt(START.plusSeconds(7200));

    @UseTestCtx(fs = "jimfs")
    private TestCliContext ctx;

    private static AccessToken renewal(String jwt, Number expiresIn, String refreshToken) {
        return new AccessToken(
            SessionToken.mkUnsafe(jwt),
            expiresIn == null ? null : expiresIn.longValue(),
            refreshToken == null ? null : RefreshToken.mkUnsafe(refreshToken)
        );
    }

    private Instant now = START;
    private final List<String> refreshCalls = new ArrayList<>();
    private Function<String, AccessToken> server;

    private final Clock clock = new Clock() {
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    };

    private static String jwtExpiringAt(Instant exp) {
        return JwtUtilsTest.jwtWithPayload("{\"exp\":" + exp.getEpochSecond() + "}");
    }

    @BeforeEach
    void setUp() {
        server = (_) -> renewal(NEW_JWT, 3600L, "new-refresh");
    }

    private AstraConfig config() {
        val config = AstraConfig.readAstraConfigFile(ctx.get(), null, true);
        config.modify((c) -> c.createWebProfile(WEB, SessionToken.mkUnsafe(OLD_JWT), RefreshToken.mkUnsafe("old-refresh"), START.plusSeconds(300), AstraEnvironment.PROD));
        config.modify((c) -> c.setLoginGrant(WEB, new AstraConfig.LoginGrant(
            Optional.empty(), List.of(), Optional.empty(), List.of(),
            "https://auth.example/session-service/v2/oauth/authorize", TOKEN_ENDPOINT, Optional.empty()
        )));
        return config;
    }

    private SessionTokenSource source(AstraConfig config) {
        val refresher = new WebLoginRefresher(ctx.get(), (_, sent) -> {
            val refreshToken = sent.unsafeUnwrap();
            refreshCalls.add(refreshToken);
            return server.apply(refreshToken);
        }, clock);

        return new SessionTokenSource(refresher, config, WEB, SessionToken.mkUnsafe(OLD_JWT), clock);
    }

    @Test
    void a_token_with_plenty_of_time_left_is_returned_without_touching_the_token_endpoint() {
        val source = source(config());

        now = START.plusSeconds(200); // 100s left, more than the margin

        assertThat(source.get().unsafeUnwrap()).isEqualTo(OLD_JWT);
        assertThat(refreshCalls).isEmpty();
    }

    @Test
    void a_token_that_passed_its_exp_during_the_command_is_renewed_before_it_is_sent() {
        val config = config();
        val source = source(config);

        now = START.plusSeconds(301);

        assertThat(source.get().unsafeUnwrap()).isEqualTo(NEW_JWT);
        assertThat(refreshCalls).containsExactly("old-refresh");
        assertThat(config.lookupProfile(WEB)).hasValueSatisfying(p -> assertThat(p.token().unsafeUnwrap()).isEqualTo(NEW_JWT));
    }

    @Test
    void a_token_within_the_margin_of_its_exp_is_renewed_and_the_new_one_is_not_renewed_again() {
        val source = source(config());

        now = START.plusSeconds(250); // 50s left

        assertThat(source.get().unsafeUnwrap()).isEqualTo(NEW_JWT);
        assertThat(source.get().unsafeUnwrap()).isEqualTo(NEW_JWT);
        assertThat(refreshCalls).hasSize(1);
    }

    @Test
    void a_token_renewed_by_another_process_is_picked_up_without_a_second_renewal() {
        val config = config();
        val source = source(config);
        val other = AstraConfig.readAstraConfigFile(ctx.get(), null, false);

        now = START.plusSeconds(250);
        new WebLoginRefresher(ctx.get(), (_, _) -> renewal(NEW_JWT, 3600L, "new-refresh"), clock).refreshIfNeeded(other, WEB);

        assertThat(source.get().unsafeUnwrap()).isEqualTo(NEW_JWT);
        assertThat(refreshCalls).isEmpty();
    }

    @Test
    void a_failed_renewal_keeps_the_still_valid_token_and_is_not_retried_on_every_request() {
        server = (_) -> { throw new AstraCliException(INVALID_TOKEN, "nope"); };
        val source = source(config());

        now = START.plusSeconds(250);

        assertThat(source.get().unsafeUnwrap()).isEqualTo(OLD_JWT);
        assertThat(source.get().unsafeUnwrap()).isEqualTo(OLD_JWT);
        assertThat(refreshCalls).hasSize(1);

        now = now.plus(SessionTokenSource.RETRY_AFTER_NO_RENEWAL);
        assertThat(source.get().unsafeUnwrap()).isEqualTo(OLD_JWT);
        assertThat(refreshCalls).hasSize(2);
    }

    @Test
    void a_failed_renewal_of_an_expired_token_tells_the_user_to_log_in_again() {
        server = (_) -> { throw new AstraCliException(INVALID_TOKEN, "nope"); };
        val source = source(config());

        now = START.plusSeconds(301);

        assertThatThrownBy(source::get)
            .isInstanceOf(AstraCliException.class)
            .hasMessageContaining("has expired");
    }

    @Test
    void a_refused_token_is_renewed_even_though_it_has_not_expired() {
        val source = source(config());

        assertThat(source.renew()).isTrue();
        assertThat(source.get().unsafeUnwrap()).isEqualTo(NEW_JWT);
        assertThat(refreshCalls).containsExactly("old-refresh");
    }

    @Test
    void a_refused_token_that_another_process_already_replaced_is_not_renewed_again() {
        val config = config();
        val source = source(config);
        val other = AstraConfig.readAstraConfigFile(ctx.get(), null, false);

        other.modify((c) -> c.rotateWebTokens(RefreshToken.mkUnsafe("old-refresh"), SessionToken.mkUnsafe(NEWEST_JWT), RefreshToken.mkUnsafe("newer-refresh"), START.plusSeconds(7200)));

        assertThat(source.renew()).isTrue();
        assertThat(source.get().unsafeUnwrap()).isEqualTo(NEWEST_JWT);
        assertThat(refreshCalls).isEmpty();
    }

    @Test
    void a_refused_token_whose_renewal_fails_while_it_is_still_valid_is_not_replaced() {
        server = (_) -> { throw new AstraCliException(INVALID_TOKEN, "nope"); };
        val source = source(config());

        assertThat(source.renew()).isFalse();
        assertThat(source.get().unsafeUnwrap()).isEqualTo(OLD_JWT);
    }

    @Test
    void a_constant_token_source_never_changes_or_renews() {
        val token = Fixtures.Token;
        val source = TokenSource.constant(token);

        assertThat(source.get()).isSameAs(token);
        assertThat(source.renew()).isFalse();
        assertThat(source.get()).isSameAs(token);
    }

    @Test
    void only_the_token_of_the_active_login_gets_a_renewing_source() {
        val provider = new GatewayProviderImpl(ctx::get);
        val login = source(config());

        assertThat(provider.tokenSource(SessionToken.mkUnsafe(OLD_JWT)).renew()).isFalse(); // no login registered yet

        provider.useSessionLogin(login);

        assertThat(provider.tokenSource(SessionToken.mkUnsafe(OLD_JWT))).isSameAs(login);
        assertThat(provider.tokenSource(Fixtures.Token).get()).isSameAs(Fixtures.Token); // a --token or AstraCS profile
        assertThat(provider.tokenSource(Fixtures.Token).renew()).isFalse();
        assertThat(refreshCalls).isEmpty();
    }
}
