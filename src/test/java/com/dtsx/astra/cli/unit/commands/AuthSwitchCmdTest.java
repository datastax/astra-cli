package com.dtsx.astra.cli.unit.commands;

import com.dtsx.astra.cli.commands.AuthSwitchCmd;
import com.dtsx.astra.cli.core.config.AstraConfig;
import com.dtsx.astra.cli.core.config.AstraConfig.LoginGrant;
import com.dtsx.astra.cli.core.config.ProfileName;
import com.dtsx.astra.cli.core.exceptions.AstraCliException;
import com.dtsx.astra.cli.core.models.AstraToken;
import com.dtsx.astra.cli.core.output.ExitCode;
import com.dtsx.astra.cli.core.output.Hint;
import com.dtsx.astra.cli.core.output.formats.OutputHuman;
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
import com.sun.net.httpserver.HttpServer;
import lombok.val;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;

import static com.dtsx.astra.cli.unit.utils.JwtUtilsTest.jwtWithPayload;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
    private static final String RENEWED_JWT = jwtWithPayload("{\"sub\":\"renewed\",\"exp\":4102444802}");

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

    private HttpServer tokenServer;
    private final AtomicInteger refreshRequests = new AtomicInteger();
    private boolean rejectRefresh = false;

    @AfterEach
    void stopTokenServer() {
        if (tokenServer != null) {
            tokenServer.stop(0);
        }
    }

    /** Stands in for the token endpoint; every refresh is answered with RENEWED_JWT and a rotated refresh token. */
    private String startTokenServer() throws IOException {
        tokenServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        tokenServer.createContext("/token", exchange -> {
            refreshRequests.incrementAndGet();
            val body = (rejectRefresh ? "{\"error\":\"invalid_grant\"}" : "{\"access_token\":\"" + RENEWED_JWT + "\",\"expires_in\":900,\"refresh_token\":\"new-refresh\"}").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(rejectRefresh ? 400 : 200, body.length);
            exchange.getResponseBody().write(body);
            exchange.getResponseBody().close();
        });
        tokenServer.start();
        return "http://127.0.0.1:" + tokenServer.getAddress().getPort();
    }

    /** A browser-login profile that can be renewed against the given endpoint. */
    private void createRenewableLogin(ProfileName name, String jwt, Instant expiresAt, String endpoint) {
        val config = AstraConfig.readAstraConfigFile(ctx.get(), null, true);

        config.modify(modCtx -> modCtx.createWebProfile(name, AstraToken.mkUnsafe(jwt), "old-refresh", expiresAt, AstraEnvironment.PROD));
        config.modify(modCtx -> modCtx.setLoginGrant(name, new LoginGrant(
            Optional.empty(), Optional.empty(), Optional.empty(), List.of(), endpoint + "/authorize", endpoint + "/token", Optional.empty()
        )));
    }

    private static class ExposedCmd extends AuthSwitchCmd {
        OutputHuman human(Supplier<SwitchResult> result) {
            return executeHuman(result);
        }
    }

    private ExposedCmd cmd() {
        val cmd = new ExposedCmd();
        cmd.initCtx(ctx.ref());
        return cmd;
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

    @Test
    void an_expired_login_that_can_be_refreshed_is_renewed_and_switched_without_the_browser() throws IOException {
        val endpoint = startTokenServer();
        createProfiles(DEFAULT, OTHER_VALID_JWT);
        createRenewableLogin(STAGING, EXPIRED_JWT, Instant.ofEpochSecond(1), endpoint);
        val login = new FakeLogin(new LoginError("must not be called"));

        val result = runSwitch(Optional.of(STAGING), login);

        assertThat(result).isEqualTo(new AuthSwitchOperation.Switched(STAGING, false));
        assertThat(login.requests).isEmpty();
        assertThat(refreshRequests).hasValue(1);
        assertThat(tokenOf(STAGING)).isEqualTo(RENEWED_JWT);
        assertThat(tokenOf(DEFAULT)).isEqualTo(RENEWED_JWT);
    }

    @Test
    void a_login_about_to_expire_is_renewed_and_switched_without_the_browser() throws IOException {
        val endpoint = startTokenServer();
        createProfiles(DEFAULT, OTHER_VALID_JWT);
        createRenewableLogin(STAGING, VALID_JWT, Instant.now().plusSeconds(30), endpoint);
        val login = new FakeLogin(new LoginError("must not be called"));

        val result = runSwitch(Optional.of(STAGING), login);

        assertThat(result).isEqualTo(new AuthSwitchOperation.Switched(STAGING, false));
        assertThat(login.requests).isEmpty();
        assertThat(refreshRequests).hasValue(1);
        assertThat(tokenOf(DEFAULT)).isEqualTo(RENEWED_JWT);
    }

    @Test
    void a_login_far_from_expiry_is_switched_without_any_network_call() throws IOException {
        val endpoint = startTokenServer();
        createProfiles(DEFAULT, OTHER_VALID_JWT);
        createRenewableLogin(STAGING, VALID_JWT, Instant.now().plusSeconds(3600), endpoint);
        val login = new FakeLogin(new LoginError("must not be called"));

        val result = runSwitch(Optional.of(STAGING), login);

        assertThat(result).isEqualTo(new AuthSwitchOperation.Switched(STAGING, false));
        assertThat(login.requests).isEmpty();
        assertThat(refreshRequests).hasValue(0);
        assertThat(tokenOf(DEFAULT)).isEqualTo(VALID_JWT);
    }

    @Test
    void switching_to_default_itself_does_not_touch_the_config() throws IOException {
        createProfiles(DEFAULT, VALID_JWT, STAGING, OTHER_VALID_JWT);
        val path = AstraConfig.resolveDefaultAstraConfigFile(ctx.get());
        val before = Files.readString(path);

        runSwitch(Optional.empty(), new FakeLogin(new LoginError("must not be called")));

        assertThat(Files.readString(path)).isEqualTo(before);
        assertThat(tokenOf(STAGING)).isEqualTo(OTHER_VALID_JWT);
    }

    @Test
    void the_output_says_switched_when_no_login_was_needed() {
        val text = cmd().human(() -> new AuthSwitchOperation.Switched(STAGING, false)).renderAsHuman(ctx.get());

        assertThat(text).contains("Switched to profile").contains("staging").doesNotContain("Logged in");
    }

    @Test
    void the_output_says_logged_in_when_the_browser_login_ran() {
        val text = cmd().human(() -> new AuthSwitchOperation.Switched(STAGING, true)).renderAsHuman(ctx.get());

        assertThat(text).contains("Logged in and switched to profile").contains("staging");
    }

    @Test
    void an_unknown_profile_fails_with_profile_not_found_and_points_to_config_list() {
        assertThatThrownBy(() -> cmd().human(() -> new AuthSwitchOperation.ProfileNotFound(ProfileName.mkUnsafe("ghost"))))
            .isInstanceOfSatisfying(AstraCliException.class, e -> {
                assertThat(e.code()).isEqualTo(ExitCode.PROFILE_NOT_FOUND);
                assertThat(e.getMessage()).contains("'ghost'");
                assertThat(e.nextSteps()).hasSize(2);
                assertThat(e.nextSteps()).extracting(Hint::command).contains("${cli.name} config list");
            });
    }

    @Test
    void a_cancelled_login_fails_with_execution_cancelled_and_says_the_profile_was_not_changed() {
        assertThatThrownBy(() -> cmd().human(() -> new AuthSwitchOperation.LoginCancelled(STAGING)))
            .isInstanceOfSatisfying(AstraCliException.class, e -> {
                assertThat(e.code()).isEqualTo(ExitCode.EXECUTION_CANCELLED);
                assertThat(e.getMessage()).contains("Profile 'staging' was not changed");
            });
    }

    @Test
    void a_failed_login_fails_with_illegal_operation_and_shows_the_reason() {
        assertThatThrownBy(() -> cmd().human(() -> new AuthSwitchOperation.LoginFailed(STAGING, "Token exchange failed: HTTP 400")))
            .isInstanceOfSatisfying(AstraCliException.class, e -> {
                assertThat(e.code()).isEqualTo(ExitCode.ILLEGAL_OPERATION);
                assertThat(e.getMessage()).contains("Token exchange failed: HTTP 400");
            });
    }

    @Test
    void a_rejected_refresh_token_stops_the_switch_while_the_access_token_is_still_valid() throws IOException {
        rejectRefresh = true;
        val endpoint = startTokenServer();
        createProfiles(DEFAULT, OTHER_VALID_JWT);
        createRenewableLogin(STAGING, VALID_JWT, Instant.now().plusSeconds(30), endpoint);
        val login = new FakeLogin(new LoginError("must not be called"));

        assertThatThrownBy(() -> runSwitch(Optional.of(STAGING), login))
            .isInstanceOf(AstraCliException.class)
            .hasMessageContaining("could not be renewed");

        assertThat(login.requests).isEmpty();
        assertThat(tokenOf(DEFAULT)).isEqualTo(OTHER_VALID_JWT);
    }

    @Test
    void a_rejected_refresh_token_on_an_expired_login_goes_to_the_browser() throws IOException {
        rejectRefresh = true;
        val endpoint = startTokenServer();
        createProfiles(DEFAULT, OTHER_VALID_JWT);
        createRenewableLogin(STAGING, EXPIRED_JWT, Instant.ofEpochSecond(1), endpoint);
        val login = new FakeLogin(new LoginSuccess(STAGING, true, Optional.empty(), Optional.empty()));

        val result = runSwitch(Optional.of(STAGING), login);

        assertThat(result).isEqualTo(new AuthSwitchOperation.Switched(STAGING, true));
        assertThat(login.requests).hasSize(1);
    }

    @Test
    void database_is_reported_as_ignored_when_the_login_is_still_valid() {
        createProfiles(DEFAULT, OTHER_VALID_JWT, STAGING, VALID_JWT);

        new AuthSwitchOperation(ctx.get(), new SwitchRequest(Optional.empty(), Optional.of(STAGING), Optional.of("https://db.example")), new FakeLogin(new LoginError("unused"))).execute();

        assertThat(ctx.rawOutput().stream().map(l -> l.unwrap())).anyMatch(l -> l.contains("Ignored --database") && l.contains("staging"));
    }

    @Test
    void no_note_is_printed_when_database_is_not_given() {
        createProfiles(DEFAULT, OTHER_VALID_JWT, STAGING, VALID_JWT);

        runSwitch(Optional.of(STAGING), new FakeLogin(new LoginError("unused")));

        assertThat(ctx.rawOutput().stream().map(l -> l.unwrap())).noneMatch(l -> l.contains("Ignored --database"));
    }
}
