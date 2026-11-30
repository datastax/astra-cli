package com.dtsx.astra.cli.unit.operations;

import com.dtsx.astra.cli.core.config.AstraConfig;
import com.dtsx.astra.cli.core.config.ProfileName;
import com.dtsx.astra.cli.core.credentials.CredentialStorageFactory;
import com.dtsx.astra.cli.core.credentials.CredentialStorageManager;
import com.dtsx.astra.cli.core.exceptions.AstraCliException;
import com.dtsx.astra.cli.core.models.AstraToken;
import com.dtsx.astra.cli.operations.LogoutOperation;
import com.dtsx.astra.cli.operations.LogoutOperation.LoggedOut;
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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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

    private final Map<String, String> secrets = new HashMap<>();
    private final List<String> revoked = new ArrayList<>();
    private final List<AstraEnvironment> revokedEnvs = new ArrayList<>();
    private boolean serverDown = false;

    private final BiConsumer<AstraEnvironment, String> revokeCall = (env, token) -> {
        if (serverDown) {
            throw new AstraCliException(IO_ISSUE, "down");
        }
        revokedEnvs.add(env);
        revoked.add(token);
    };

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

    private AstraConfig config() {
        return AstraConfig.readAstraConfigFile(ctx.get(), null, true);
    }

    private void webLogin(AstraConfig config, String name, String refresh, AstraEnvironment env) {
        config.modify((c) -> c.createWebProfile(ProfileName.mkUnsafe(name), AstraToken.parse(JWT).getRight(), refresh, EXPIRES_AT, env));
    }

    @Test
    void revokes_the_refresh_token_then_removes_the_profile_and_its_keychain_entries() {
        val config = config();
        webLogin(config, "web", "the-refresh", AstraEnvironment.DEV);

        val result = new LogoutOperation(config, WEB, revokeCall).execute();

        assertThat(result).isEqualTo(new LoggedOut(List.of(WEB), true));
        assertThat(revoked).containsExactly("the-refresh");
        assertThat(revokedEnvs).containsExactly(AstraEnvironment.DEV);
        assertThat(secrets).isEmpty();
        assertThat(config.profiles()).isEmpty();
    }

    @Test
    void also_removes_the_default_copy_of_the_same_login_but_not_other_logins() {
        val config = config();
        webLogin(config, "web", "the-refresh", AstraEnvironment.PROD);
        config.modify((c) -> c.setDefault(WEB));
        webLogin(config, "other", "other-refresh", AstraEnvironment.PROD);

        val result = new LogoutOperation(config, WEB, revokeCall).execute();

        assertThat(result).isInstanceOfSatisfying(LoggedOut.class, (r) -> {
            assertThat(r.removedProfiles()).containsExactlyInAnyOrder(ProfileName.DEFAULT, WEB);
            assertThat(r.revokedOnServer()).isTrue();
        });
        assertThat(revoked).containsExactly("the-refresh");
        assertThat(config.profiles()).singleElement().satisfies(p -> assertThat(p.nameOrDefault().unwrap()).isEqualTo("other"));
        assertThat(secrets).containsOnlyKeys("other.ASTRA_SESSION_TOKEN", "other.ASTRA_REFRESH_TOKEN");
    }

    @Test
    void revokes_the_access_token_when_there_is_no_refresh_token() {
        val config = config();
        webLogin(config, "web", null, AstraEnvironment.PROD);

        new LogoutOperation(config, WEB, revokeCall).execute();

        assertThat(revoked).containsExactly(JWT);
        assertThat(config.profiles()).isEmpty();
    }

    @Test
    void still_removes_the_profile_when_the_server_cannot_be_reached() {
        serverDown = true;
        val config = config();
        webLogin(config, "web", "the-refresh", AstraEnvironment.PROD);

        val result = new LogoutOperation(config, WEB, revokeCall).execute();

        assertThat(result).isEqualTo(new LoggedOut(List.of(WEB), false));
        assertThat(secrets).isEmpty();
        assertThat(config.profiles()).isEmpty();
    }

    @Test
    void leaves_pasted_token_profiles_alone() {
        val config = config();
        config.modify((c) -> c.createProfile(WEB, Fixtures.Token, AstraEnvironment.PROD));

        val result = new LogoutOperation(config, WEB, revokeCall).execute();

        assertThat(result).isEqualTo(new NotABrowserLogin(WEB));
        assertThat(revoked).isEmpty();
        assertThat(config.profiles()).hasSize(1);
    }

    @Test
    void reports_a_missing_profile() {
        val result = new LogoutOperation(config(), WEB, revokeCall).execute();

        assertThat(result).isEqualTo(new ProfileNotFound(WEB));
    }

    @Test
    void config_get_can_still_read_the_token_of_a_keychain_profile_by_key() {
        val config = config();
        webLogin(config, "web", "the-refresh", AstraEnvironment.PROD);

        val result = new ConfigGetOperation(config, new GetConfigRequest("web", Optional.of(AstraConfig.SESSION_TOKEN_KEY))).execute();

        assertThat(result).isEqualTo(new SpecificKeyValue(JWT));
    }
}
