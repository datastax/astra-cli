package com.dtsx.astra.cli.unit.commands;

import com.dtsx.astra.cli.commands.config.ConfigLogoutCmd;
import com.dtsx.astra.cli.core.config.AstraConfig;
import com.dtsx.astra.cli.core.config.AstraConfig.LoginGrant;
import com.dtsx.astra.cli.core.config.ProfileName;
import com.dtsx.astra.cli.core.exceptions.AstraCliException;
import com.dtsx.astra.cli.core.output.ExitCode;
import com.dtsx.astra.cli.core.output.Hint;
import com.dtsx.astra.cli.core.models.AstraToken;
import com.dtsx.astra.cli.core.properties.CliPropertiesImpl;
import com.dtsx.astra.cli.operations.LogoutOperation.LogoutResult;
import com.dtsx.astra.cli.operations.LogoutOperation.NotABrowserLogin;
import com.dtsx.astra.cli.operations.LogoutOperation.ProfileNotFound;
import com.dtsx.astra.cli.operations.Operation;
import com.dtsx.astra.cli.operations.LogoutOperation.LoggedOut;
import com.dtsx.astra.cli.operations.LogoutOperation.Revocation;
import com.dtsx.astra.cli.testlib.extensions.context.TestCliContext;
import com.dtsx.astra.cli.testlib.extensions.context.UseTestCtx;
import com.dtsx.astra.cli.testlib.extensions.context.TestCliContext.StderrLine;
import com.dtsx.astra.sdk.utils.AstraEnvironment;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import lombok.val;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Checks the text printed by {@link ConfigLogoutCmd} for the three revocation outcomes.
 * The operation itself is covered by {@link LogoutOperationTest}.
 */
public class ConfigLogoutCmdTest {

    @UseTestCtx(fs = "jimfs")
    private TestCliContext ctx;

    private static final ProfileName WEB = ProfileName.mkUnsafe("web");
    private static final String JWT = "eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJ4In0.c2lnbmF0dXJl";

    private HttpServer server;

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    private ConfigLogoutCmd cmd() {
        val cmd = new ConfigLogoutCmd();
        cmd.initCtx(ctx.ref());
        cmd.$profileName = Optional.of(WEB);
        return cmd;
    }

    private static class OpExposingLogoutCmd extends ConfigLogoutCmd {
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

    private String render(ConfigLogoutCmd cmd, LoggedOut result) {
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

    @Test
    void a_missing_profile_fails_with_profile_not_found_and_points_to_config_list() {
        assertThatThrownBy(() -> cmd().execute(() -> new ProfileNotFound(WEB)))
            .isInstanceOfSatisfying(AstraCliException.class, e -> {
                assertThat(e.code()).isEqualTo(ExitCode.PROFILE_NOT_FOUND);
                assertThat(e.getMessage()).contains("'web'");
                assertThat(e.nextSteps()).extracting(Hint::command).containsExactly("${cli.name} config list");
            });
    }

    @Test
    void a_pasted_token_profile_fails_with_illegal_operation_and_points_to_config_delete() {
        assertThatThrownBy(() -> cmd().execute(() -> new NotABrowserLogin(WEB)))
            .isInstanceOfSatisfying(AstraCliException.class, e -> {
                assertThat(e.code()).isEqualTo(ExitCode.ILLEGAL_OPERATION);
                assertThat(e.getMessage()).contains("'web'");
                assertThat(e.nextSteps()).extracting(Hint::command).containsExactly("${cli.name} config delete web");
            });
    }

    @Test
    void json_output_lists_the_removed_profiles_and_the_revocation_outcome() throws IOException {
        val mapper = new ObjectMapper();

        val revoked = mapper.readTree(cmd().execute(() -> new LoggedOut(List.of(ProfileName.DEFAULT, WEB), Revocation.REVOKED)).renderAsJson()).path("data");
        assertThat(revoked.path("removedProfiles")).extracting(n -> n.asText()).containsExactly("default", "web");
        assertThat(revoked.path("revokedOnServer").asBoolean()).isTrue();
        assertThat(revoked.path("refreshTokenRevocation").asText()).isEqualTo("REVOKED");

        val failed = mapper.readTree(cmd().execute(() -> new LoggedOut(List.of(WEB), Revocation.FAILED)).renderAsJson()).path("data");
        assertThat(failed.path("removedProfiles")).extracting(n -> n.asText()).containsExactly("web");
        assertThat(failed.path("revokedOnServer").asBoolean()).isFalse();
        assertThat(failed.path("refreshTokenRevocation").asText()).isEqualTo("FAILED");

        val skipped = mapper.readTree(cmd().execute(() -> new LoggedOut(List.of(WEB), Revocation.NOT_ATTEMPTED)).renderAsJson()).path("data");
        assertThat(skipped.path("revokedOnServer").asBoolean()).isFalse();
        assertThat(skipped.path("refreshTokenRevocation").asText()).isEqualTo("NOT_ATTEMPTED");
    }

    @Test
    void an_invalid_environment_profile_name_fails_instead_of_logging_out_of_another_profile() {
        val config = AstraConfig.readAstraConfigFile(ctx.get(), null, true);
        webLogin(config, "work");

        assertThatThrownBy(() -> logout(Optional.empty(), "<profile>"))
            .isInstanceOfSatisfying(AstraCliException.class, e -> assertThat(e.code()).isEqualTo(ExitCode.PARSE_ISSUE));
        assertThat(AstraConfig.readAstraConfigFile(ctx.get(), null, false).lookupProfile(ProfileName.mkUnsafe("work"))).isPresent();
    }

    @Test
    void a_grant_without_a_revocation_endpoint_is_not_attempted_and_the_profile_is_removed() {
        val config = AstraConfig.readAstraConfigFile(ctx.get(), null, true);
        webLogin(config, "web");
        config.modify(c -> c.setLoginGrant(WEB, new LoginGrant(
            Optional.empty(), Optional.empty(), Optional.empty(), List.of(),
            "https://auth.example/oauth/authorize", "https://auth.example/oauth/token", Optional.empty()
        )));

        val result = logout(Optional.of(WEB), null);

        assertThat(result).isEqualTo(new LoggedOut(List.of(WEB), Revocation.NOT_ATTEMPTED));
        assertThat(AstraConfig.readAstraConfigFile(ctx.get(), null, false).profiles()).isEmpty();
    }

    @Test
    void revokes_against_a_live_server_with_the_refresh_token_and_client_id() throws IOException {
        val bodies = startServer(200);
        val config = AstraConfig.readAstraConfigFile(ctx.get(), null, true);
        webLoginAgainstServer(config, "web");

        val result = logout(Optional.of(WEB), null);

        assertThat(result).isEqualTo(new LoggedOut(List.of(WEB), Revocation.REVOKED));
        assertThat(bodies).singleElement().satisfies(body -> {
            assertThat(body).contains("token=web-refresh");
            assertThat(body).contains("client_id=");
        });
        assertThat(AstraConfig.readAstraConfigFile(ctx.get(), null, false).profiles()).isEmpty();
    }

    @Test
    void a_login_shared_with_the_default_profile_is_revoked_once_and_both_are_removed() throws IOException {
        val bodies = startServer(200);
        val config = AstraConfig.readAstraConfigFile(ctx.get(), null, true);
        webLoginAgainstServer(config, "web");
        config.modify(c -> c.setDefault(WEB));

        val result = logout(Optional.of(WEB), null);

        assertThat(result).isInstanceOfSatisfying(LoggedOut.class, r -> {
            assertThat(r.removedProfiles()).containsExactlyInAnyOrder(ProfileName.DEFAULT, WEB);
            assertThat(r.revocation()).isEqualTo(Revocation.REVOKED);
        });
        assertThat(bodies).hasSize(1);
        assertThat(AstraConfig.readAstraConfigFile(ctx.get(), null, false).profiles()).isEmpty();
    }

    @Test
    void a_server_error_warns_and_still_removes_the_profile() throws IOException {
        startServer(500);
        val config = AstraConfig.readAstraConfigFile(ctx.get(), null, true);
        webLoginAgainstServer(config, "web");

        val result = logout(Optional.of(WEB), null);

        assertThat(result).isEqualTo(new LoggedOut(List.of(WEB), Revocation.FAILED));
        assertThat(AstraConfig.readAstraConfigFile(ctx.get(), null, false).profiles()).isEmpty();
        assertThat(stderr()).anyMatch(l -> l.contains("Could not revoke the login at the server") && l.contains("HTTP 500"));
    }

    @Test
    void an_unreachable_server_warns_and_still_removes_the_profile() throws IOException {
        startServer(200);
        val config = AstraConfig.readAstraConfigFile(ctx.get(), null, true);
        webLoginAgainstServer(config, "web");
        server.stop(0);

        val result = logout(Optional.of(WEB), null);

        assertThat(result).isEqualTo(new LoggedOut(List.of(WEB), Revocation.FAILED));
        assertThat(AstraConfig.readAstraConfigFile(ctx.get(), null, false).profiles()).isEmpty();
        assertThat(stderr()).anyMatch(l -> l.contains("Could not revoke the login at the server"));
    }

    private List<String> stderr() {
        return ctx.rawOutput().stream().filter(l -> l instanceof StderrLine).map(l -> l.unwrap()).toList();
    }

    /** Starts a server whose revoke endpoint answers with the given status; returns the request bodies it receives. */
    private List<String> startServer(int status) throws IOException {
        val bodies = new ArrayList<String>();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v2/oauth/revoke", exchange -> {
            bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
        });
        server.start();
        return bodies;
    }

    private void webLoginAgainstServer(AstraConfig config, String name) {
        val base = "http://127.0.0.1:" + server.getAddress().getPort() + "/v2/oauth";
        webLogin(config, name);
        config.modify(c -> c.setLoginGrant(ProfileName.mkUnsafe(name), new LoginGrant(
            Optional.empty(), Optional.empty(), Optional.empty(), List.of(),
            base + "/authorize", base + "/token", Optional.of(base + "/revoke")
        )));
    }
}
