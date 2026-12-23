package com.dtsx.astra.cli.unit.commands;

import com.dtsx.astra.cli.commands.AbstractConnectedCmd;
import com.dtsx.astra.cli.commands.AbstractConnectedCmd.ProfileContext;
import com.dtsx.astra.cli.commands.AbstractConnectedCmd.ProfileSource;
import com.dtsx.astra.cli.commands.ConnectionOptions;
import com.dtsx.astra.cli.commands.ConnectionOptions.ConfigSpec;
import com.dtsx.astra.cli.commands.ConnectionOptions.CredsSpec;
import com.dtsx.astra.cli.core.config.AstraConfig;
import com.dtsx.astra.cli.core.config.Profile;
import com.dtsx.astra.cli.core.config.ProfileName;
import com.dtsx.astra.cli.core.config.SessionTokenSource;
import com.dtsx.astra.cli.core.exceptions.AstraCliException;
import com.dtsx.astra.cli.core.models.AstraToken;
import com.dtsx.astra.cli.gateways.weblogin.WebLoginGateway;
import com.dtsx.astra.cli.gateways.weblogin.WebLoginGatewayImpl;
import com.dtsx.astra.cli.core.output.ExitCode;
import com.dtsx.astra.cli.core.properties.CliPropertiesImpl;
import com.dtsx.astra.cli.operations.Operation;
import com.dtsx.astra.cli.testlib.Fixtures;
import com.dtsx.astra.cli.testlib.doubles.GatewayProviderMock;
import com.dtsx.astra.cli.testlib.extensions.context.TestCliContext;
import com.dtsx.astra.cli.testlib.extensions.context.UseTestCtx;
import com.dtsx.astra.cli.unit.utils.JwtUtilsTest;
import com.dtsx.astra.sdk.utils.AstraEnvironment;
import com.sun.net.httpserver.HttpServer;
import lombok.SneakyThrows;
import lombok.val;
import net.jqwik.api.Example;
import net.jqwik.api.ForAll;
import net.jqwik.api.Group;
import net.jqwik.api.Property;
import net.jqwik.api.PropertyDefaults;
import net.jqwik.api.constraints.UseType;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static com.dtsx.astra.cli.utils.StringUtils.trimIndent;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assumptions.assumeThat;

@Group
@PropertyDefaults(tries = 25)
public class AbstractConnectedCmdTest {
    @UseTestCtx(fs = "jimfs")
    private TestCliContext ctx;

    @Group
    public class profileAndSource {
        @Group
        public class Forced {
            @Property
            public void always_uses_forced_test_profile(@ForAll Profile profile, @ForAll @UseType ConnectionOptions connOpts) {
                ctx.modify(c -> c.withForceProfileForTesting(Optional.of(profile)));

                val cmd = mkCmdWithOpts(ctx, connOpts);

                assertThat(cmd.profileContext()).isEqualTo(new ProfileContext(profile, new ProfileSource.Forced(profile), List.of()));
            }
        }

        @Group
        public class FromArgs {
            @Property
            public void reconstructs_profile_from_args_given_env(@ForAll AstraToken token, @ForAll AstraEnvironment env) {
                test_reconstructs_profile_from_args(token, Optional.of(env), env);
            }

            @Property
            public void reconstructs_profile_from_args_defaulting_env(@ForAll AstraToken token) {
                test_reconstructs_profile_from_args(token, Optional.empty(), AstraEnvironment.PROD);
            }

            private void test_reconstructs_profile_from_args(AstraToken token, Optional<AstraEnvironment> givenEnv, AstraEnvironment expectedEnv) {
                val endpoint = givenEnv.map(AstraEnvironment::getEndPoint);

                val opts = mkOpts(o -> o.$creds = new CredsSpec(token, givenEnv.map(Objects::toString), endpoint));
                val cmd = mkCmdWithOpts(opts);

                val expectedProfile = new Profile(Optional.empty(), token, expectedEnv);
                val expectedSource = new ProfileSource.FromArgs(token, expectedEnv);
                assertThat(cmd.profileContext()).isEqualTo(new ProfileContext(expectedProfile, expectedSource, List.of()));
            }
        }

        @Group
        public class CustomFile {
            @Property
            public void loads_given_profile_from_custom_file(@ForAll Profile profile) {
                test_loading_profile_from_custom_file(profile, "custom/location/astrarc", profile.name());
            }

            @Property
            public void loads_default_profile_from_custom_file(@ForAll Profile baseProfile) {
                val defaultProfile = new Profile(Optional.of(ProfileName.DEFAULT), baseProfile.token(), baseProfile.env());
                test_loading_profile_from_custom_file(defaultProfile, "i/like/cars", Optional.empty());
            }

            @Property
            public void loads_env_var_controlled_profile_from_custom_file(@ForAll Profile profile) {
                ctx.modify(c -> c.withProperties(new CliPropertiesImpl() {
                    @Override
                    public String useProfile() {
                        return profile.name().orElseThrow().unwrap();
                    }
                }));
                test_loading_profile_from_custom_file(profile, "not/a.json", Optional.empty());
            }

            private void test_loading_profile_from_custom_file(Profile profile, String rcFilePathStr, Optional<ProfileName> argsProfile) {
                assumeThat(profile.isReconstructedFromCreds()).isFalse();

                val rcFilePath = initRcFile(rcFilePathStr, profile);

                val opts = mkOpts(o -> o.$config = new ConfigSpec(Optional.of(rcFilePath), argsProfile));
                val cmd = mkCmdWithOpts(opts);

                val expectedSource = new ProfileSource.CustomFile(rcFilePath, profile.nameOrDefault());
                assertThat(cmd.profileContext().source()).isEqualTo(expectedSource);
            }
        }

        @Group
        public class DefaultFile {
            @Property
            @SneakyThrows
            public void only_profiles_matching_token_and_env_become_mirrors(@ForAll List<Profile> candidates) {
                val others = candidates.stream()
                    .filter(p -> p.name().isPresent() && !p.isDefault())
                    .collect(Collectors.toMap(Profile::nameOrDefault, p -> p, (a, b) -> a))
                    .values();

                val cfgPath = AstraConfig.resolveDefaultAstraConfigFile(ctx.get());
                Files.createDirectories(cfgPath.getParent());

                var ini = "[default]\nASTRA_DB_APPLICATION_TOKEN=" + Fixtures.Token.unsafeUnwrap() + "\n";
                for (val p : others) {
                    ini += "\n[" + p.nameOrDefault().unwrap() + "]\n";
                    ini += "ASTRA_DB_APPLICATION_TOKEN=" + p.token().unsafeUnwrap() + "\n";
                    if (p.env() != AstraEnvironment.PROD) ini += "ASTRA_ENV=" + p.env().name() + "\n";
                    if (p.env().isLocal())                ini += "ASTRA_LOCAL_ENDPOINT=" + p.env().getEndPoint() + "\n";
                }
                Files.writeString(cfgPath, ini);

                val expectedMirrors = others.stream()
                    .filter(p -> p.token().equals(Fixtures.Token) && p.env().equals(AstraEnvironment.PROD))
                    .map(Profile::nameOrDefault)
                    .toList();

                assertThat(mkCmdWithOpts(new ConnectionOptions()).profileContext().mirrors())
                    .containsExactlyInAnyOrderElementsOf(expectedMirrors);
            }
        }
    }

    @Group
    public class expiredLogin {
        private static final String EXPIRED_JWT = JwtUtilsTest.jwtWithPayload("{\"sub\":\"u\",\"exp\":1000000000}");
        private static final String VALID_JWT = JwtUtilsTest.jwtWithPayload("{\"sub\":\"u\",\"exp\":4000000000}");

        @SneakyThrows
        private void writeDefaultProfile(String token) {
            val cfgPath = AstraConfig.resolveDefaultAstraConfigFile(ctx.get());
            Files.createDirectories(cfgPath.getParent());
            Files.writeString(cfgPath, "[default]\nASTRA_SESSION_TOKEN=" + token + "\n");
        }

        @Example
        public void expired_login_jwt_is_rejected_with_a_login_hint() {
            writeDefaultProfile(EXPIRED_JWT);

            val cmd = mkCmdWithOpts(new ConnectionOptions());

            assertThatThrownBy(cmd::profileContext)
                .isInstanceOf(AstraCliException.class)
                .hasMessageContaining("Your Astra login has expired")
                .satisfies(e -> assertThat(((AstraCliException) e).nextSteps()).anyMatch(h -> h.command().equals("${cli.name} config login")));
        }

        @Example
        @SneakyThrows
        public void expired_login_jwt_on_a_named_profile_hints_at_login_without_changing_the_default() {
            val cfgPath = AstraConfig.resolveDefaultAstraConfigFile(ctx.get());
            Files.createDirectories(cfgPath.getParent());
            Files.writeString(cfgPath, "[work]\nASTRA_SESSION_TOKEN=" + EXPIRED_JWT + "\n");

            val cmd = mkCmdWithOpts(mkOpts(o -> o.$config = new ConfigSpec(Optional.empty(), Optional.of(ProfileName.mkUnsafe("work")))));

            assertThatThrownBy(cmd::profileContext)
                .isInstanceOf(AstraCliException.class)
                .satisfies(e -> assertThat(((AstraCliException) e).nextSteps()).anyMatch(h -> h.command().equals("${cli.name} config login work")));
        }

        @Example
        public void unexpired_login_jwt_is_used_as_is() {
            writeDefaultProfile(VALID_JWT);

            assertThat(mkCmdWithOpts(new ConnectionOptions()).profile().token().unsafeUnwrap()).isEqualTo(VALID_JWT);
        }

        @Example
        @SneakyThrows
        public void astracs_profile_is_not_checked_for_expiry() {
            val cfgPath = AstraConfig.resolveDefaultAstraConfigFile(ctx.get());
            Files.createDirectories(cfgPath.getParent());
            Files.writeString(cfgPath, "[default]\nASTRA_DB_APPLICATION_TOKEN=" + Fixtures.Token.unsafeUnwrap() + "\n");

            assertThat(mkCmdWithOpts(new ConnectionOptions()).profile().isSessionToken()).isFalse();
        }
    }

    @Group
    public class renewal {
        private static final String DUE_JWT = JwtUtilsTest.jwtWithPayload("{\"sub\":\"old\",\"exp\":4000000000}");
        private static final String RENEWED_JWT = JwtUtilsTest.jwtWithPayload("{\"sub\":\"new\",\"exp\":4000000000}");

        private final AtomicInteger refreshRequests = new AtomicInteger();
        private Runnable beforeRefreshReply = () -> {};

        private HttpServer startTokenServer() throws IOException {
            val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/token", exchange -> {
                refreshRequests.incrementAndGet();
                beforeRefreshReply.run();
                val body = ("{\"access_token\":\"" + RENEWED_JWT + "\",\"expires_in\":900,\"refresh_token\":\"new-refresh\"}").getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
                exchange.getResponseBody().close();
            });
            server.start();
            useRealLoginGateway(new ArrayList<>());
            return server;
        }

        /** A default profile whose access token expired long ago, so a refresh is due, plus whatever {@code extraKeys} adds. */
        @SneakyThrows
        private String writeDueLogin(HttpServer server, String extraKeys) {
            val endpoint = "http://127.0.0.1:" + server.getAddress().getPort();
            val cfgPath = AstraConfig.resolveDefaultAstraConfigFile(ctx.get());
            val content = "[default]\n"
                + "ASTRA_SESSION_TOKEN=" + DUE_JWT + "\n"
                + "ASTRA_REFRESH_TOKEN=old-refresh\n"
                + "ASTRA_TOKEN_EXPIRES_AT=1000000000\n"
                + "ASTRA_GRANT_AUTHORIZE_ENDPOINT=" + endpoint + "/authorize\n"
                + "ASTRA_GRANT_TOKEN_ENDPOINT=" + endpoint + "/token\n"
                + extraKeys;

            Files.createDirectories(cfgPath.getParent());
            Files.writeString(cfgPath, content);
            return content;
        }

        @Example
        @SneakyThrows
        public void a_due_login_is_renewed_before_the_command_uses_it() {
            val server = startTokenServer();
            try {
                writeDueLogin(server, "");

                assertThat(mkCmdWithOpts(new ConnectionOptions()).profile().token().unsafeUnwrap()).isEqualTo(RENEWED_JWT);
                assertThat(refreshRequests).hasValue(1);
            } finally {
                server.stop(0);
            }
        }

        @Example
        @SneakyThrows
        public void a_profile_deleted_by_another_process_during_renewal_is_reported_as_not_found() {
            val server = startTokenServer();
            try {
                writeDueLogin(server, "");
                val cfgPath = AstraConfig.resolveDefaultAstraConfigFile(ctx.get());
                beforeRefreshReply = () -> {
                    try {
                        Files.writeString(cfgPath, "[other]\nASTRA_DB_APPLICATION_TOKEN=" + Fixtures.Token.unsafeUnwrap() + "\n");
                    } catch (IOException e) {
                        throw new RuntimeException(e);
                    }
                };

                assertThatThrownBy(() -> mkCmdWithOpts(new ConnectionOptions()).profile())
                    .isInstanceOf(AstraCliException.class)
                    .hasMessageContaining("No default profile exists")
                    .satisfies(e -> assertThat(((AstraCliException) e).code()).isEqualTo(ExitCode.PROFILE_NOT_FOUND));
                assertThat(refreshRequests).hasValue(1);
            } finally {
                server.stop(0);
            }
        }

        @Example
        @SneakyThrows
        public void a_command_that_requires_an_astracs_token_does_not_renew_or_rewrite_a_due_login() {
            val server = startTokenServer();
            try {
                val written = writeDueLogin(server, "");

                val cmd = mkCmdWithOpts(ctx, new ConnectionOptions(), true);

                assertThat(cmd.profile().token().unsafeUnwrap()).isEqualTo(DUE_JWT);
                assertThat(refreshRequests).hasValue(0);
                assertThat(Files.readString(AstraConfig.resolveDefaultAstraConfigFile(ctx.get()))).isEqualTo(written);
            } finally {
                server.stop(0);
            }
        }

        @Example
        @SneakyThrows
        public void an_astracs_profile_is_not_renewed_even_if_it_carries_leftover_login_keys() {
            val server = startTokenServer();
            try {
                writeDueLogin(server, "ASTRA_DB_APPLICATION_TOKEN=" + Fixtures.Token.unsafeUnwrap() + "\n");

                assertThat(mkCmdWithOpts(new ConnectionOptions()).profile().token()).isEqualTo(Fixtures.Token);
                assertThat(refreshRequests).hasValue(0);
            } finally {
                server.stop(0);
            }
        }

        @Example
        @SneakyThrows
        public void a_token_given_on_the_command_line_never_triggers_a_renewal() {
            val server = startTokenServer();
            try {
                val written = writeDueLogin(server, "");

                val opts = mkOpts(o -> o.$creds = new CredsSpec(Fixtures.Token, Optional.empty(), Optional.empty()));

                assertThat(mkCmdWithOpts(opts).profile().token()).isEqualTo(Fixtures.Token);
                assertThat(refreshRequests).hasValue(0);
                assertThat(Files.readString(AstraConfig.resolveDefaultAstraConfigFile(ctx.get()))).isEqualTo(written);
            } finally {
                server.stop(0);
            }
        }

        private List<SessionTokenSource> recordSessionLogins() {
            val logins = new ArrayList<SessionTokenSource>();
            useRealLoginGateway(logins);
            return logins;
        }

        // renewal talks to the token server above, so it needs the real gateway rather than a mock
        private void useRealLoginGateway(List<SessionTokenSource> logins) {
            ctx.modify(c -> c.withGateways(new GatewayProviderMock() {
                @Override
                public WebLoginGateway mkWebLoginGateway() {
                    return new WebLoginGatewayImpl(ctx.get());
                }

                @Override
                public void useSessionLogin(SessionTokenSource login) {
                    logins.add(login);
                }
            }));
        }

        @Example
        @SneakyThrows
        public void a_login_profile_hands_its_renewed_token_to_the_gateways_to_keep_renewing() {
            val server = startTokenServer();
            try {
                writeDueLogin(server, "");
                val logins = recordSessionLogins();

                val token = mkCmdWithOpts(new ConnectionOptions()).profile().token();

                assertThat(logins).singleElement().satisfies(login -> {
                    assertThat(login.isFor(token)).isTrue();
                    assertThat(login.get()).isEqualTo(token);
                });
                assertThat(refreshRequests).hasValue(1); // the one before the command started; asking the source adds none
            } finally {
                server.stop(0);
            }
        }

        @Example
        @SneakyThrows
        public void an_astracs_profile_and_a_token_given_on_the_command_line_keep_a_fixed_token() {
            val server = startTokenServer();
            try {
                writeDueLogin(server, "ASTRA_DB_APPLICATION_TOKEN=" + Fixtures.Token.unsafeUnwrap() + "\n");
                val logins = recordSessionLogins();

                mkCmdWithOpts(new ConnectionOptions()).profile();
                mkCmdWithOpts(mkOpts(o -> o.$creds = new CredsSpec(Fixtures.Token, Optional.empty(), Optional.empty()))).profile();

                assertThat(logins).isEmpty();
            } finally {
                server.stop(0);
            }
        }
    }

    @SneakyThrows
    private Path initRcFile(String pathStr, Profile profile) {
        val tokenKey = profile.isSessionToken() ? AstraConfig.SESSION_TOKEN_KEY : AstraConfig.TOKEN_KEY;
        var content = """
          [%s]
          %s=%s
        """.formatted(
            profile.name().orElseThrow(),
            tokenKey,
            profile.token().unsafeUnwrap()
        );

        if (profile.env() != AstraEnvironment.PROD) {
            content += "\nASTRA_ENV=" + profile.env().name();
        }

        if (profile.env().isLocal()) {
            content += "\nASTRA_LOCAL_ENDPOINT=" + profile.env().getEndPoint();
        }

        val path = ctx.get().path(pathStr);
        Files.createDirectories(path.getParent());
        Files.writeString(path, trimIndent(content));
        return path;
    }

    private ConnectionOptions mkOpts(Consumer<ConnectionOptions> useOpts) {
        val opts = new ConnectionOptions();
        useOpts.accept(opts);
        return opts;
    }

    @SneakyThrows
    private AbstractConnectedCmd<?> mkCmdWithOpts(ConnectionOptions opts) {
        return mkCmdWithOpts(ctx, opts);
    }

    @SneakyThrows
    private AbstractConnectedCmd<?> mkCmdWithOpts(TestCliContext ctx, ConnectionOptions opts) {
        return mkCmdWithOpts(ctx, opts, false);
    }

    @SneakyThrows
    private AbstractConnectedCmd<?> mkCmdWithOpts(TestCliContext ctx, ConnectionOptions opts, boolean requiresAstraCsToken) {
        val instance = new AbstractConnectedCmd<>() {
            protected Operation<Object> mkOperation() { return null; }

            @Override
            protected boolean requiresAstraCsToken() { return requiresAstraCsToken; }
        };
        instance.initCtx(ctx.ref());

        val field = AbstractConnectedCmd.class.getDeclaredField("$connOpts");
        field.setAccessible(true);
        field.set(instance, opts);

        return instance;
    }
}
