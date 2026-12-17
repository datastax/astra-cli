package com.dtsx.astra.cli.snapshot.commands;

import com.dtsx.astra.cli.core.config.AstraConfig;
import com.dtsx.astra.cli.core.config.Profile;
import com.dtsx.astra.cli.core.config.ProfileName;
import com.dtsx.astra.cli.core.datatypes.Either;
import com.dtsx.astra.cli.core.models.AstraToken;
import com.dtsx.astra.cli.core.output.formats.OutputType;
import com.dtsx.astra.cli.gateways.db.DbGateway;
import com.dtsx.astra.cli.gateways.downloads.DownloadsGateway;
import com.dtsx.astra.cli.gateways.org.OrgGateway;
import com.dtsx.astra.cli.snapshot.BaseCmdSnapshotTest;
import com.dtsx.astra.cli.snapshot.SnapshotTestOptions.SnapshotTestOptionsModifier;
import com.dtsx.astra.cli.snapshot.annotations.TestForDifferentOutputs;
import com.dtsx.astra.cli.snapshot.annotations.TestForHumanOutput;
import com.dtsx.astra.cli.testlib.Fixtures;
import com.dtsx.astra.cli.testlib.extensions.context.TestCliContext;
import com.dtsx.astra.sdk.utils.AstraEnvironment;
import lombok.SneakyThrows;
import lombok.val;

import java.nio.file.Files;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

public class OAuthProfileSnapshotTest extends BaseCmdSnapshotTest {
    private static final String JWT_HEADER = "eyJhbGciOiJSUzI1NiJ9";
    private static final String JWT_PAYLOAD = "eyJzdWIiOiJvYXV0aC11c2VyIn0";
    private static final String JWT = JWT_HEADER + "." + JWT_PAYLOAD + ".c2lnbmF0dXJl";

    private static final Profile OAUTH_PROFILE = new Profile(
        Optional.of(ProfileName.mkUnsafe("work")),
        AstraToken.mkUnsafe(JWT),
        AstraEnvironment.DEV,
        Profile.TokenKind.SESSION
    );

    private static final String OAUTH_ONLY_RC = """
        [work]
        ASTRA_SESSION_TOKEN=%s
        ASTRA_ENV=DEV
        """.formatted(JWT);

    private static final String MIXED_RC = OAUTH_ONLY_RC + """

        [prod]
        ASTRA_DB_APPLICATION_TOKEN=%s
        ASTRA_ENV=DEV

        [staging]
        ASTRA_DB_APPLICATION_TOKEN=%s
        ASTRA_ENV=DEV
        """.formatted(Fixtures.Token.unsafeUnwrap(), Fixtures.Token.unsafeUnwrap());

    private static final String DEFAULT_ASTRA_CS_RC = OAUTH_ONLY_RC + """

        [default]
        ASTRA_DB_APPLICATION_TOKEN=%s
        ASTRA_ENV=DEV
        """.formatted(Fixtures.Token.unsafeUnwrap());

    private static final String ASTRA_CS_ONLY_RC = """
        [prod]
        ASTRA_DB_APPLICATION_TOKEN=%s
        ASTRA_ENV=DEV
        """.formatted(Fixtures.Token.unsafeUnwrap());

    private final SnapshotTestOptionsModifier oauthNoNetwork = o -> o
        .useJimfs()
        .forceProfile(OAUTH_PROFILE)
        .gateway(DbGateway.class)
        .gateway(DownloadsGateway.class)
        .gateway(OrgGateway.class)
        .verify(g -> verifyNoInteractions(g.dbGateway(), g.downloadsGateway(), g.orgGateway()));

    private final SnapshotTestOptionsModifier astraCsInstallFails = o -> o
        .useJimfs()
        .gateway(DbGateway.class)
        .gateway(DownloadsGateway.class, mock -> {
            doReturn(Either.left("offline")).when(mock).downloadCqlsh(any());
            doReturn(Either.left("offline")).when(mock).downloadDsbulk(any());
        });

    private final SnapshotTestOptionsModifier astraCsDotEnv = o -> o
        .useJimfs()
        .gateway(OrgGateway.class, mock -> when(mock.find(any(), any())).thenReturn(Fixtures.Organization))
        .gateway(DbGateway.class, mock -> when(mock.findOne(any())).thenReturn(Fixtures.Databases.One));

    @SneakyThrows
    private void writeRc(TestCliContext ctx, String content) {
        val path = AstraConfig.resolveDefaultAstraConfigFile(ctx.get());
        Files.createDirectories(path.getParent());
        Files.writeString(path, content);
    }

    @SneakyThrows
    private void writeRcAt(TestCliContext ctx, String path, String content) {
        Files.writeString(ctx.get().fs().getPath(path), content);
    }

    private void assertNoTokenText(CmdOutput output) {
        val all = output.toSnapshot();

        assertThat(output.exitCode()).isNotZero();
        assertThat(all)
            .doesNotContain(JWT)
            .doesNotContain(JWT_HEADER)
            .doesNotContain(JWT_PAYLOAD)
            .doesNotContain(Fixtures.Token.unsafeUnwrap())
            .doesNotContain("AstraCS:");
    }

    private void verifyBlocked(String cmd, OutputType outputType, String rc) {
        assertNoTokenText(verifyRun(cmd, outputType, oauthNoNetwork, c -> writeRc(c, rc)));
    }

    @TestForDifferentOutputs
    public void cqlsh_start_blocked_lists_astracs_profiles(OutputType outputType) {
        verifyBlocked("db cqlsh start ${DatabaseName}", outputType, MIXED_RC);
    }

    @TestForHumanOutput
    public void cqlsh_start_blocked_without_astracs_profiles(OutputType outputType) {
        verifyBlocked("db cqlsh start ${DatabaseName}", outputType, OAUTH_ONLY_RC);
    }

    @TestForHumanOutput
    public void cqlsh_start_blocked_hints_profile_flag_when_only_default_holds_astracs_token(OutputType outputType) {
        verifyBlocked("db cqlsh start ${DatabaseName}", outputType, DEFAULT_ASTRA_CS_RC);
    }

    @TestForHumanOutput
    public void cqlsh_start_blocked_hints_config_file_for_custom_config_file(OutputType outputType) {
        assertNoTokenText(verifyRun("db cqlsh start ${DatabaseName} -cf /custom_astrarc -p work", outputType, o -> o
            .useJimfs()
            .gateway(DbGateway.class)
            .gateway(DownloadsGateway.class)
            .gateway(OrgGateway.class)
            .verify(g -> verifyNoInteractions(g.dbGateway(), g.downloadsGateway(), g.orgGateway())),
            c -> {
                c.modify(x -> x.withForceProfileForTesting(Optional.empty()));
                writeRcAt(c, "/custom_astrarc", MIXED_RC);
            }));
    }

    @TestForHumanOutput
    public void cqlsh_exec_blocked(OutputType outputType) {
        verifyBlocked("db cqlsh exec ${DatabaseName} -e CONSISTENCY", outputType, MIXED_RC);
    }

    @TestForHumanOutput
    public void dsbulk_load_blocked(OutputType outputType) {
        verifyBlocked("db dsbulk load ${DatabaseName} --url data.csv", outputType, MIXED_RC);
    }

    @TestForHumanOutput
    public void dsbulk_unload_blocked(OutputType outputType) {
        verifyBlocked("db dsbulk unload ${DatabaseName}", outputType, MIXED_RC);
    }

    @TestForHumanOutput
    public void dsbulk_count_blocked(OutputType outputType) {
        verifyBlocked("db dsbulk count ${DatabaseName}", outputType, MIXED_RC);
    }

    @TestForHumanOutput
    public void dotenv_print_blocked(OutputType outputType) {
        verifyBlocked("dotenv print --db ${DatabaseName}", outputType, MIXED_RC);
    }

    @TestForHumanOutput
    public void dotenv_write_blocked(OutputType outputType) {
        verifyBlocked("dotenv write --db ${DatabaseName}", outputType, MIXED_RC);
    }

    @TestForHumanOutput
    public void create_dotenv_blocked(OutputType outputType) {
        verifyBlocked("db create-dotenv ${DatabaseName} --print", outputType, MIXED_RC);
    }

    @TestForHumanOutput
    public void cqlsh_start_astracs_profile_is_not_blocked(OutputType outputType) {
        verifyRun("db cqlsh start ${DatabaseName}", outputType, astraCsInstallFails);
    }

    @TestForHumanOutput
    public void cqlsh_exec_astracs_profile_is_not_blocked(OutputType outputType) {
        verifyRun("db cqlsh exec ${DatabaseName} -e CONSISTENCY", outputType, astraCsInstallFails);
    }

    @TestForHumanOutput
    public void dsbulk_load_astracs_profile_is_not_blocked(OutputType outputType) {
        verifyRun("db dsbulk load ${DatabaseName} --url data.csv", outputType, astraCsInstallFails);
    }

    @TestForHumanOutput
    public void dsbulk_unload_astracs_profile_is_not_blocked(OutputType outputType) {
        verifyRun("db dsbulk unload ${DatabaseName}", outputType, astraCsInstallFails);
    }

    @TestForHumanOutput
    public void dsbulk_count_astracs_profile_is_not_blocked(OutputType outputType) {
        verifyRun("db dsbulk count ${DatabaseName}", outputType, astraCsInstallFails);
    }

    @TestForHumanOutput
    public void dotenv_print_astracs_profile_is_not_blocked(OutputType outputType) {
        verifyRun("dotenv print -k ASTRA_DB_ID --db ${DatabaseName}", outputType, astraCsDotEnv);
    }

    @TestForHumanOutput
    public void dotenv_write_astracs_profile_is_not_blocked(OutputType outputType) {
        verifyRun("dotenv write -k ASTRA_DB_ID --db ${DatabaseName}", outputType, astraCsDotEnv);
    }

    @TestForHumanOutput
    public void create_dotenv_astracs_profile_is_not_blocked(OutputType outputType) {
        verifyRun("db create-dotenv ${DatabaseName} --print --keys ASTRA_DB_ID", outputType, astraCsDotEnv);
    }

    @TestForDifferentOutputs
    public void token_get_notes_short_lived_jwt_for_oauth_profile(OutputType outputType) {
        verifyRun("token get", outputType, o -> o.forceProfile(OAUTH_PROFILE));
    }

    @TestForDifferentOutputs
    public void token_get_has_no_note_for_astracs_profile(OutputType outputType) {
        verifyRun("token get", outputType, o -> o);
    }

    @TestForDifferentOutputs
    public void config_list_notes_oauth_profiles(OutputType outputType) {
        verifyRun("config list", outputType, o -> o.useJimfs(), c -> writeRc(c, MIXED_RC));
    }

    @TestForDifferentOutputs
    public void config_list_has_no_note_without_oauth_profiles(OutputType outputType) {
        verifyRun("config list", outputType, o -> o.useJimfs(), c -> writeRc(c, ASTRA_CS_ONLY_RC));
    }

    @TestForDifferentOutputs
    public void config_get_token_key_notes_short_lived_jwt(OutputType outputType) {
        verifyRun("config get work --key ASTRA_SESSION_TOKEN", outputType, o -> o.useJimfs(), c -> writeRc(c, MIXED_RC));
    }

    @TestForDifferentOutputs
    public void config_get_profile_notes_short_lived_jwt(OutputType outputType) {
        verifyRun("config get work", outputType, o -> o.useJimfs(), c -> writeRc(c, MIXED_RC));
    }

    @TestForDifferentOutputs
    public void config_get_token_key_has_no_note_for_astracs_profile(OutputType outputType) {
        verifyRun("config get prod --key ASTRA_DB_APPLICATION_TOKEN", outputType, o -> o.useJimfs(), c -> writeRc(c, MIXED_RC));
    }
}
