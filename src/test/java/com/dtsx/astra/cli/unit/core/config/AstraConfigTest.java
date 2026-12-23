package com.dtsx.astra.cli.unit.core.config;

import com.dtsx.astra.cli.core.models.RefreshToken;
import com.dtsx.astra.cli.core.config.AstraConfig;
import com.dtsx.astra.cli.core.config.Profile;
import com.dtsx.astra.cli.core.config.ProfileName;
import com.dtsx.astra.cli.core.exceptions.AstraCliException;
import com.dtsx.astra.cli.core.models.SessionToken;
import com.dtsx.astra.cli.core.exceptions.internal.config.AstraConfigFileException;
import com.dtsx.astra.cli.testlib.Fixtures;
import com.dtsx.astra.cli.testlib.extensions.context.TestCliContext;
import com.dtsx.astra.cli.testlib.extensions.context.UseTestCtx;
import com.dtsx.astra.cli.unit.utils.JwtUtilsTest;
import com.dtsx.astra.sdk.utils.AstraEnvironment;
import lombok.SneakyThrows;
import lombok.val;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static com.dtsx.astra.cli.core.output.ExitCode.FILE_ISSUE;
import static com.dtsx.astra.cli.core.output.ExitCode.PARSE_ISSUE;
import static com.dtsx.astra.cli.utils.StringUtils.trimIndent;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class AstraConfigTest {
    @UseTestCtx(fs = "jimfs")
    private TestCliContext ctx;

    @Nested
    public class session_token {
        private static final String JWT = "eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJ1c2VyMSJ9.sig";

        @Test
        @SneakyThrows
        public void session_key_alone_is_a_session_profile() {
            val path = ctx.get().path(".astrarc");
            Files.writeString(path, "[work]\nASTRA_SESSION_TOKEN=" + JWT + "\n");

            val profile = AstraConfig.readAstraConfigFile(ctx.get(), path, false).lookupProfile(ProfileName.mkUnsafe("work")).orElseThrow();

            assertThat(profile.isSessionToken()).isTrue();
            assertThat(profile.token()).isInstanceOf(SessionToken.class);
            assertThat(profile.token().unsafeUnwrap()).isEqualTo(JWT);
        }

        @Test
        @SneakyThrows
        public void app_key_alone_is_an_astracs_profile() {
            val path = ctx.get().path(".astrarc");
            Files.writeString(path, "[work]\nASTRA_DB_APPLICATION_TOKEN=" + Fixtures.Token.unsafeUnwrap() + "\n");

            val profile = AstraConfig.readAstraConfigFile(ctx.get(), path, false).lookupProfile(ProfileName.mkUnsafe("work")).orElseThrow();

            assertThat(profile.isSessionToken()).isFalse();
            assertThat(profile.token()).isEqualTo(Fixtures.Token);
        }

        @Test
        @SneakyThrows
        public void app_key_wins_when_both_keys_are_present() {
            val path = ctx.get().path(".astrarc");
            Files.writeString(path, "[work]\nASTRA_DB_APPLICATION_TOKEN=" + Fixtures.Token.unsafeUnwrap() + "\nASTRA_SESSION_TOKEN=" + JWT + "\n");

            val profile = AstraConfig.readAstraConfigFile(ctx.get(), path, false).lookupProfile(ProfileName.mkUnsafe("work")).orElseThrow();

            assertThat(profile.isSessionToken()).isFalse();
            assertThat(profile.token()).isEqualTo(Fixtures.Token);
        }
    }

    @Nested
    public class rotating_web_tokens {
        private static final String OLD_JWT = "eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJ1c2VyMSJ9.old";
        private static final String NEW_JWT = "eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJ1c2VyMiJ9.new";
        private static final Instant EXPIRES_AT = Instant.ofEpochSecond(2_000_000_000L);

        @Test
        public void only_sections_holding_the_rotated_refresh_token_are_updated() {
            val config = AstraConfig.readAstraConfigFile(ctx.get(), null, true);
            config.modify((c) -> {
                c.createWebProfile(ProfileName.mkUnsafe("work"), SessionToken.mkUnsafe(OLD_JWT), RefreshToken.mkUnsafe("refresh-a"), EXPIRES_AT, AstraEnvironment.PROD);
                c.setDefault(ProfileName.mkUnsafe("work"));
                c.createWebProfile(ProfileName.mkUnsafe("older"), SessionToken.mkUnsafe(OLD_JWT), RefreshToken.mkUnsafe("refresh-b"), EXPIRES_AT, AstraEnvironment.PROD);
            });

            config.modify((c) -> c.rotateWebTokens(RefreshToken.mkUnsafe("refresh-a"), SessionToken.mkUnsafe(NEW_JWT), RefreshToken.mkUnsafe("refresh-a2"), EXPIRES_AT));

            for (val name : new String[] { "work", "default" }) {
                assertThat(config.lookupSection(name).flatMap(s -> s.lookupKey(AstraConfig.SESSION_TOKEN_KEY))).hasValue(NEW_JWT);
                assertThat(config.lookupSection(name).flatMap(s -> s.lookupKey(AstraConfig.REFRESH_TOKEN_KEY))).hasValue("refresh-a2");
            }
            assertThat(config.lookupSection("older").flatMap(s -> s.lookupKey(AstraConfig.SESSION_TOKEN_KEY))).hasValue(OLD_JWT);
            assertThat(config.lookupSection("older").flatMap(s -> s.lookupKey(AstraConfig.REFRESH_TOKEN_KEY))).hasValue("refresh-b");
        }
    }

    @Nested
    public class login_grant {
        private static final String JWT = "eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJ1c2VyMSJ9.sig";
        private static final Instant EXPIRES_AT = Instant.ofEpochSecond(2_000_000_000L);

        private static final AstraConfig.LoginGrant GRANT = new AstraConfig.LoginGrant(
            Optional.of("db:read"),
            List.of("https://db.apps.astra.datastax.com"),
            Optional.of("db:read"),
            List.of("https://db.apps.astra.datastax.com/other", "https://second.example"),
            "https://auth.example/authorize",
            "https://auth.example/token",
            Optional.of("https://auth.example/revoke")
        );

        @Test
        public void grant_round_trips_through_the_profile_section() {
            val config = AstraConfig.readAstraConfigFile(ctx.get(), null, true);
            config.modify((c) -> {
                c.createWebProfile(ProfileName.mkUnsafe("work"), SessionToken.mkUnsafe(JWT), RefreshToken.mkUnsafe("refresh-a"), EXPIRES_AT, AstraEnvironment.PROD);
                c.setLoginGrant(ProfileName.mkUnsafe("work"), GRANT);
            });

            assertThat(config.lookupLoginGrant(ProfileName.mkUnsafe("work"))).hasValue(GRANT);
        }

        @Test
        public void grant_keys_are_separate_from_the_token_keys() {
            val config = AstraConfig.readAstraConfigFile(ctx.get(), null, true);
            config.modify((c) -> {
                c.createWebProfile(ProfileName.mkUnsafe("work"), SessionToken.mkUnsafe(JWT), RefreshToken.mkUnsafe("refresh-a"), EXPIRES_AT, AstraEnvironment.PROD);
                c.setLoginGrant(ProfileName.mkUnsafe("work"), GRANT);
            });

            val section = config.lookupSection("work").orElseThrow();
            assertThat(section.lookupKey(AstraConfig.SESSION_TOKEN_KEY)).hasValue(JWT);
            assertThat(section.lookupKey(AstraConfig.GRANT_TOKEN_ENDPOINT_KEY)).hasValue("https://auth.example/token");
            assertThat(section.lookupKey(AstraConfig.GRANT_AUD_KEY)).hasValue("https://db.apps.astra.datastax.com/other https://second.example");
        }

        @Test
        public void profile_without_grant_keys_still_loads_and_has_no_grant() {
            val config = AstraConfig.readAstraConfigFile(ctx.get(), null, true);
            config.modify((c) -> c.createWebProfile(ProfileName.mkUnsafe("work"), SessionToken.mkUnsafe(JWT), RefreshToken.mkUnsafe("refresh-a"), EXPIRES_AT, AstraEnvironment.PROD));

            assertThat(config.lookupProfile(ProfileName.mkUnsafe("work"))).isPresent();
            assertThat(config.lookupLoginGrant(ProfileName.mkUnsafe("work"))).isEmpty();
        }

        @Test
        public void rotating_tokens_keeps_the_grant() {
            val config = AstraConfig.readAstraConfigFile(ctx.get(), null, true);
            config.modify((c) -> {
                c.createWebProfile(ProfileName.mkUnsafe("work"), SessionToken.mkUnsafe(JWT), RefreshToken.mkUnsafe("refresh-a"), EXPIRES_AT, AstraEnvironment.PROD);
                c.setLoginGrant(ProfileName.mkUnsafe("work"), GRANT);
            });

            config.modify((c) -> c.rotateWebTokens(RefreshToken.mkUnsafe("refresh-a"), SessionToken.mkUnsafe(JWT + "2"), RefreshToken.mkUnsafe("refresh-a2"), EXPIRES_AT));

            assertThat(config.lookupLoginGrant(ProfileName.mkUnsafe("work"))).hasValue(GRANT);
        }
    }

    @Nested
    public class web_login_profile {
        private static final String JWT = "eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJ1c2VyMSJ9.sig";
        private static final Instant EXPIRES_AT = Instant.ofEpochSecond(2_000_000_000L);

        @Test
        public void stores_the_session_token_with_its_refresh_token_and_expiry() {
            val config = AstraConfig.readAstraConfigFile(ctx.get(), null, true);
            config.modify((c) -> c.createWebProfile(ProfileName.mkUnsafe("work"), SessionToken.mkUnsafe(JWT), RefreshToken.mkUnsafe("refresh-a"), EXPIRES_AT, AstraEnvironment.PROD));

            val section = config.lookupSection("work").orElseThrow();
            assertThat(section.lookupKey(AstraConfig.SESSION_TOKEN_KEY)).hasValue(JWT);
            assertThat(section.lookupKey(AstraConfig.REFRESH_TOKEN_KEY)).hasValue("refresh-a");
            assertThat(section.lookupKey(AstraConfig.TOKEN_EXPIRES_AT_KEY)).hasValue("2000000000");
            assertThat(section.lookupKey(AstraConfig.TOKEN_KEY)).isEmpty();
        }

        /** A profile with no stored expiry, as a hand-edited config file could hold; login itself always stores one. */
        @SneakyThrows
        private AstraConfig readProfileWithoutStoredExpiry(String sessionToken) {
            val path = ctx.get().path(".astrarc");
            Files.writeString(path, """
                [work]
                ASTRA_SESSION_TOKEN=%s
                ASTRA_REFRESH_TOKEN=refresh-a
                """.formatted(sessionToken));
            return AstraConfig.readAstraConfigFile(ctx.get(), path, false);
        }

        @Test
        public void a_login_without_a_stored_expiry_takes_it_from_the_access_token() {
            val config = readProfileWithoutStoredExpiry(JwtUtilsTest.jwtWithPayload("{\"exp\":2000000000}"));

            assertThat(config.lookupWebLogin(ProfileName.mkUnsafe("work"))).hasValueSatisfying(l -> assertThat(l.expiresAt()).isEqualTo(EXPIRES_AT));
        }

        @Test
        public void a_stored_expiry_wins_over_the_one_in_the_access_token() {
            val config = AstraConfig.readAstraConfigFile(ctx.get(), null, true);
            val jwt = JwtUtilsTest.jwtWithPayload("{\"exp\":2100000000}");
            config.modify((c) -> c.createWebProfile(ProfileName.mkUnsafe("work"), SessionToken.mkUnsafe(jwt), RefreshToken.mkUnsafe("refresh-a"), EXPIRES_AT, AstraEnvironment.PROD));

            assertThat(config.lookupWebLogin(ProfileName.mkUnsafe("work"))).hasValueSatisfying(l -> assertThat(l.expiresAt()).isEqualTo(EXPIRES_AT));
        }

        @Test
        public void a_login_with_no_stored_expiry_and_no_exp_in_the_access_token_cannot_be_renewed() {
            val config = readProfileWithoutStoredExpiry(JWT);

            assertThat(config.lookupWebLogin(ProfileName.mkUnsafe("work"))).isEmpty();
        }

        @Test
        @SneakyThrows
        public void section_with_astracs_key_is_not_a_web_login() {
            val path = ctx.get().path(".astrarc");
            Files.writeString(path, """
                [work]
                ASTRA_SESSION_TOKEN=%s
                ASTRA_DB_APPLICATION_TOKEN=%s
                """.formatted(JWT, Fixtures.Token.unsafeUnwrap()));

            val config = AstraConfig.readAstraConfigFile(ctx.get(), path, false);
            assertThat(config.profilesSharingLogin(ProfileName.mkUnsafe("work"))).isEmpty();
        }
    }

    @Nested
    public class locking {
        private static final ProfileName FIRST = ProfileName.mkUnsafe("first");
        private static final ProfileName SECOND = ProfileName.mkUnsafe("second");
        private static final ProfileName THIRD = ProfileName.mkUnsafe("third");

        private List<String> profileNamesOnDisk() {
            return AstraConfig.readAstraConfigFile(ctx.get(), null, false).profiles().stream()
                .map(p -> p.nameOrDefault().unwrap())
                .toList();
        }

        @Test
        public void a_stale_instance_keeps_changes_written_by_another_instance_since_it_was_read() {
            val stale = AstraConfig.readAstraConfigFile(ctx.get(), null, true);
            stale.modify((c) -> c.createProfile(FIRST, Fixtures.Token, AstraEnvironment.PROD));

            val other = AstraConfig.readAstraConfigFile(ctx.get(), null, false);
            other.modify((c) -> c.createProfile(SECOND, Fixtures.Token, AstraEnvironment.PROD));

            stale.modify((c) -> c.createProfile(THIRD, Fixtures.Token, AstraEnvironment.PROD));

            assertThat(profileNamesOnDisk()).containsExactlyInAnyOrder("first", "second", "third");
            assertThat(stale.profiles()).hasSize(3);
        }

        @Test
        public void modify_inside_withLock_does_not_wait_for_the_lock_it_already_holds() {
            val config = AstraConfig.readAstraConfigFile(ctx.get(), null, true);
            val other = AstraConfig.readAstraConfigFile(ctx.get(), null, false);

            config.withLock(() -> {
                config.modify((c) -> c.createProfile(FIRST, Fixtures.Token, AstraEnvironment.PROD));
                other.modify((c) -> c.createProfile(SECOND, Fixtures.Token, AstraEnvironment.PROD));
            });

            assertThat(profileNamesOnDisk()).containsExactlyInAnyOrder("first", "second");
        }
    }

    @Nested
    public class errors {
        @Test
        public void default_file_not_found() {
            assertThatThrownBy(() -> AstraConfig.readAstraConfigFile(ctx.get(), null, false))
                .asInstanceOf(InstanceOfAssertFactories.throwable(AstraCliException.class))
                .hasMessageContaining("Error: The default configuration file (%s) does not exist.", AstraConfig.resolveDefaultAstraConfigFile(ctx.get()))
                .satisfies(ex -> assertThat(ex.code()).isEqualTo(FILE_ISSUE));
        }

        @Test
        public void given_file_not_found() {
            val path = ctx.get().path("does/not/exist");

            assertThatThrownBy(() -> AstraConfig.readAstraConfigFile(ctx.get(), path, false))
                .asInstanceOf(InstanceOfAssertFactories.throwable(AstraCliException.class))
                .hasMessageContaining("Error: The given configuration file at %s could not be found.", path)
                .satisfies(ex -> assertThat(ex.code()).isEqualTo(FILE_ISSUE));
        }

        @Test
        @SneakyThrows
        public void ini_parse_exceptions_wrapped_and_rethrown() {
            val path = ctx.get().path(".astrarc");

            Files.writeString(path, "!@#12312312");

            assertThatThrownBy(() -> AstraConfig.readAstraConfigFile(ctx.get(), path, false))
                .asInstanceOf(InstanceOfAssertFactories.throwable(AstraCliException.class))
                .hasMessageContaining("An error occurred parsing the configuration file '.astrarc'")
                .hasMessageContaining("Unknown syntax")
                .satisfies(ex -> assertThat(ex.code()).isEqualTo(PARSE_ISSUE));
        }

        @Test
        @SneakyThrows
        public void invalid_profile_missing_token_fails_fast() {
            val path = ctx.get().path(".astrarc");
            Files.writeString(path, trimIndent("""
              [default]
            """));

            assertThatThrownBy(() -> AstraConfig.readAstraConfigFile(ctx.get(), path, false))
                .asInstanceOf(InstanceOfAssertFactories.throwable(AstraConfigFileException.class))
                .hasMessageContaining("default")
                .hasMessageContaining("Missing required key")
                .hasMessageContaining("ASTRA_DB_APPLICATION_TOKEN")
                .hasMessageContaining("ASTRA_SESSION_TOKEN")
                .satisfies(ex -> assertThat(ex.code()).isEqualTo(PARSE_ISSUE));
        }

        @Test
        @SneakyThrows
        public void invalid_profile_bad_token_fails_fast() {
            val path = ctx.get().path(".astrarc");
            Files.writeString(path, trimIndent("""
              [my-profile]
              ASTRA_DB_APPLICATION_TOKEN=not-a-valid-token
            """));

            assertThatThrownBy(() -> AstraConfig.readAstraConfigFile(ctx.get(), path, false))
                .asInstanceOf(InstanceOfAssertFactories.throwable(AstraConfigFileException.class))
                .hasMessageContaining("my-profile")
                .hasMessageContaining("ASTRA_DB_APPLICATION_TOKEN")
                .hasMessageContaining("Astra token should start with 'AstraCS:'")
                .satisfies(ex -> assertThat(ex.code()).isEqualTo(PARSE_ISSUE));
        }

        @Test
        @SneakyThrows
        public void invalid_profile_bad_env_fails_fast() {
            val path = ctx.get().path(".astrarc");
            Files.writeString(path, trimIndent("""
              [my-profile]
              ASTRA_DB_APPLICATION_TOKEN=${token}
              ASTRA_ENV=not-a-valid-env
            """.replace("${token}", Fixtures.Token.unsafeUnwrap())));

            assertThatThrownBy(() -> AstraConfig.readAstraConfigFile(ctx.get(), path, false))
                .asInstanceOf(InstanceOfAssertFactories.throwable(AstraConfigFileException.class))
                .hasMessageContaining("my-profile")
                .hasMessageContaining("ASTRA_ENV")
                .hasMessageContaining("Got 'not-a-valid-env', expected one of (prod|dev|test|local)")
                .satisfies(ex -> assertThat(ex.code()).isEqualTo(PARSE_ISSUE));
        }

        @Test
        @SneakyThrows
        public void invalid_profile_bad_name_fails_fast() {
            val path = ctx.get().path(".astrarc");
            Files.writeString(path, trimIndent("""
              [<invalid-name>]
              ASTRA_DB_APPLICATION_TOKEN=${token}
            """.replace("${token}", Fixtures.Token.unsafeUnwrap())));

            assertThatThrownBy(() -> AstraConfig.readAstraConfigFile(ctx.get(), path, false))
                .asInstanceOf(InstanceOfAssertFactories.throwable(AstraConfigFileException.class))
                .hasMessageContaining("<invalid-name>")
                .hasMessageContaining("Error parsing profile name")
                .hasMessageContaining("Profile name should not be enclosed in angle brackets... did you forget to replace a placeholder?")
                .satisfies(ex -> assertThat(ex.code()).isEqualTo(PARSE_ISSUE));
        }
    }

    @Nested
    public class lifecycle {
        @Test
        @SneakyThrows
        public void creating_new_file() {
            val config = AstraConfig.readAstraConfigFile(ctx.get(), null, true);

            assertThat(config.profiles()).isEmpty();
            assertThat(config.backingFile()).isRegularFile();

            // add initial profile
            config.modify((ctx) -> {
                ctx.createProfile(ProfileName.mkUnsafe("my-profile"), Fixtures.Token, AstraEnvironment.PROD);
            });

            assertThat(config.profiles()).hasSize(1);

            assertThat(config.profiles().getFirst())
                .satisfies((p) -> {
                    assertThat(p.name()).contains(ProfileName.mkUnsafe("my-profile"));
                    assertThat(p.token().unsafeUnwrap()).isEqualTo(Fixtures.Token.unsafeUnwrap());
                    assertThat(p.env()).isEqualTo(AstraEnvironment.PROD);
                });

            // set it as default
            config.modify((ctx) -> {
                ctx.setDefault(ProfileName.mkUnsafe("my-profile"));
            });

            assertThat(config.profiles()).hasSize(2);

            assertThat(config.profiles().getLast())
                .extracting(Profile::nameOrDefault)
                .extracting(ProfileName::unwrap)
                .isEqualTo("default");

            // add profiles in different envs
            config.modify((ctx) -> {
                ctx.createProfile(ProfileName.mkUnsafe("dev"), Fixtures.Token, AstraEnvironment.DEV);
                ctx.createProfile(ProfileName.mkUnsafe("test"), Fixtures.Token, AstraEnvironment.TEST);
            });

            assertThat(config.profiles()).hasSize(4);

            config.modify((ctx) -> {
                ctx.deleteProfile(ProfileName.mkUnsafe("dev"));
            });

            assertThat(config.backingFile()).hasContent(trimIndent("""
              [my-profile]
              ASTRA_DB_APPLICATION_TOKEN=${token}
            
              [default]
              ASTRA_DB_APPLICATION_TOKEN=${token}
            
              [test]
              ASTRA_DB_APPLICATION_TOKEN=${token}
              ASTRA_ENV=TEST
            """.replace("${token}", Fixtures.Token.unsafeUnwrap())));
        }

        @Test
        @SneakyThrows
        public void from_existing_valid_file() {
            val path = ctx.get().path("yay config yay");

            Files.writeString(path, trimIndent("""
              # default profile with source link
              [default]
              ASTRA_DB_APPLICATION_TOKEN=${token}

              # valid profile w/ default env
              [valid/default]
              ASTRA_DB_APPLICATION_TOKEN=${token}

              # valid profile w/ custom env
              [valid/dev]
              ASTRA_DB_APPLICATION_TOKEN=${token}
              ASTRA_ENV=dev

              # duplicate profile
              [semi-invalid/duplicate]
              ASTRA_DB_APPLICATION_TOKEN=${token}

              # duplicate profile
              [semi-invalid/duplicate]
              ASTRA_DB_APPLICATION_TOKEN=${token}
            """.replace("${token}", Fixtures.Token.unsafeUnwrap())));

            val config = AstraConfig.readAstraConfigFile(ctx.get(), path, false);

            assertThat(config.profiles()).hasSize(5);

            // default profile with sourceForDefault
            assertThat(config.profiles().getFirst())
                .satisfies((p) -> {
                    assertThat(p.name()).contains(ProfileName.DEFAULT);
                    assertThat(p.token().unsafeUnwrap()).isEqualTo(Fixtures.Token.unsafeUnwrap());
                    assertThat(p.env()).isEqualTo(AstraEnvironment.PROD);
                });

            // valid profile w/ custom env
            assertThat(config.lookupProfile(ProfileName.mkUnsafe("valid/dev")))
                .isPresent()
                .get()
                .satisfies((p) -> {
                    assertThat(p.name()).contains(ProfileName.mkUnsafe("valid/dev"));
                    assertThat(p.token().unsafeUnwrap()).isEqualTo(Fixtures.Token.unsafeUnwrap());
                    assertThat(p.env()).isEqualTo(AstraEnvironment.DEV);
                });

            // lookup non-existent
            assertThat(config.lookupProfile(ProfileName.mkUnsafe("non-existent"))).isEmpty();

            // lookup duplicate throws exception
            assertThatThrownBy(() -> config.lookupProfile(ProfileName.mkUnsafe("semi-invalid/duplicate")))
                .asInstanceOf(InstanceOfAssertFactories.throwable(AstraConfigFileException.class))
                .hasMessageContaining("Multiple profiles found for name @'!semi-invalid/duplicate!@");

            // existence tests
            assertThat(config.profileExists(ProfileName.mkUnsafe("non-existent"))).isFalse();
            assertThat(config.profileExists(ProfileName.mkUnsafe("valid/default"))).isTrue();
            assertThat(config.profileExists(ProfileName.mkUnsafe("valid/dev"))).isTrue();
            assertThat(config.profileExists(ProfileName.DEFAULT)).isTrue();

            // lookupSection
            assertThat(config.lookupSection("non-existent")).isEmpty();
            assertThat(config.lookupSection("valid/dev"))
                .isPresent()
                .get()
                .satisfies((s) -> {
                    assertThat(s.name()).isEqualTo("valid/dev");
                    assertThat(s.lookupKey("ASTRA_DB_APPLICATION_TOKEN")).contains(Fixtures.Token.unsafeUnwrap());
                    assertThat(s.lookupKey("ASTRA_ENV")).contains("dev");
                });

            // modifying - delete and create
            config.modify((ctx) -> {
                ctx.deleteProfile(ProfileName.mkUnsafe("valid/default"));
                ctx.createProfile(ProfileName.mkUnsafe("new-profile"), Fixtures.Token, AstraEnvironment.TEST);
            });

            assertThat(config.profileExists(ProfileName.mkUnsafe("valid/default"))).isFalse();
            assertThat(config.profileExists(ProfileName.mkUnsafe("new-profile"))).isTrue();
        }

        @Test
        @SneakyThrows
        public void renaming_profile_updates_default_source() {
            val path = ctx.get().path("rename_config");

            Files.writeString(path, trimIndent("""
              [default]
              ASTRA_DB_APPLICATION_TOKEN=${token}

              [old-name]
              ASTRA_DB_APPLICATION_TOKEN=${token}
            """.replace("${token}", Fixtures.Token.unsafeUnwrap())));

            val config = AstraConfig.readAstraConfigFile(ctx.get(), path, false);

            config.modify((ctx) -> {
                ctx.renameProfile(ProfileName.mkUnsafe("old-name"), ProfileName.mkUnsafe("new-name"));
            });

            assertThat(config.profileExists(ProfileName.mkUnsafe("old-name"))).isFalse();
            assertThat(config.profileExists(ProfileName.mkUnsafe("new-name"))).isTrue();
        }
    }
}
