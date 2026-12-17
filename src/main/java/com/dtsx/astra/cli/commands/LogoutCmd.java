package com.dtsx.astra.cli.commands;

import com.dtsx.astra.cli.commands.config.AbstractConfigCmd;
import com.dtsx.astra.cli.core.CliConstants.$Profile;
import com.dtsx.astra.cli.core.completions.impls.AvailableProfilesCompletion;
import com.dtsx.astra.cli.core.config.ProfileName;
import com.dtsx.astra.cli.core.exceptions.AstraCliException;
import com.dtsx.astra.cli.core.help.Example;
import com.dtsx.astra.cli.core.output.Hint;
import com.dtsx.astra.cli.core.output.formats.OutputAll;
import com.dtsx.astra.cli.core.properties.CliProperties.ConstEnvVars;
import com.dtsx.astra.cli.operations.LogoutOperation;
import com.dtsx.astra.cli.operations.LogoutOperation.*;
import com.dtsx.astra.cli.operations.Operation;
import com.dtsx.astra.cli.utils.WebLoginClient;
import lombok.val;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static com.dtsx.astra.cli.core.config.WebLoginRefresher.CLIENT_ID;
import static com.dtsx.astra.cli.core.output.ExitCode.ILLEGAL_OPERATION;
import static com.dtsx.astra.cli.core.output.ExitCode.PARSE_ISSUE;
import static com.dtsx.astra.cli.utils.CollectionUtils.sequencedMapOf;

@Command(
    name = "logout",
    description = {
        "Log out of an Astra session and revoke credentials",
        "",
        "The login is revoked on the server (per the session-service source, this also expires the linked AstraCS token), and the profile is removed from your configuration file."
    }
)
@Example(
    comment = "Log out of the default profile",
    command = "${cli.name} logout"
)
@Example(
    comment = "Log out of a specific profile",
    command = "${cli.name} logout -p my_profile"
)
public class LogoutCmd extends AbstractConfigCmd<LogoutResult> {
    @Option(
        names = { $Profile.LONG, $Profile.SHORT },
        description = "The @|code .astrarc|@ profile to log out of. Can be set via @|code " + ConstEnvVars.PROFILE + "|@.",
        completionCandidates = AvailableProfilesCompletion.class,
        paramLabel = $Profile.LABEL
    )
    public Optional<ProfileName> $profileName;

    @Override
    public final OutputAll execute(Supplier<LogoutResult> result) {
        return switch (result.get()) {
            case LoggedOut r -> handleLoggedOut(r);
            case ProfileNotFound(var name) -> throw profileNotFound(name);
            case NotABrowserLogin(var name) -> throwNotABrowserLogin(name);
        };
    }

    private OutputAll handleLoggedOut(LoggedOut r) {
        val names = r.removedProfiles().stream().map(ctx::highlight).collect(Collectors.joining(", "));
        val noun = r.removedProfiles().size() == 1 ? "profile" : "profiles";

        val lines = new ArrayList<String>();
        lines.add("Logged out. Removed %s %s from this machine.".formatted(noun, names));
        lines.add("");

        lines.add(switch (r.revocation()) {
            case REVOKED -> "Refresh token revoked at the login server. Per the session-service source, the linked AstraCS token expires too.";
            case FAILED -> "Refresh token: could not be revoked at the login server. The local login was removed, but the grant may still be active on the server.";
            case NOT_ATTEMPTED -> "Refresh token: not revoked at the login server, no revocation endpoint is stored. The local login was removed, but the grant may still be active on the server.";
        });

        if (!r.revokedOnServer()) {
            lines.add("");
            lines.add("The access token stays valid until it expires.");
        }

        return OutputAll.response(String.join("\n", lines), sequencedMapOf(
            "removedProfiles", r.removedProfiles().stream().map(ProfileName::unwrap).toList(),
            "revokedOnServer", r.revokedOnServer(),
            "refreshTokenRevocation", r.revocation().name()
        ));
    }

    private <T> T throwNotABrowserLogin(ProfileName name) {
        throw new AstraCliException(ILLEGAL_OPERATION, """
          @|bold,red Error: Profile '%s' was not created with a browser login, so there is nothing to log out of.|@

          To remove a profile that uses a pasted token, delete it instead.
        """.formatted(name), List.of(
            new Hint("Delete the profile", "${cli.name} config delete " + name)
        ));
    }

    @Override
    protected Operation<LogoutResult> mkOperation() {
        return new LogoutOperation(
            config(false),
            resolveProfileName(),
            (grant, token) -> {
                try {
                    new WebLoginClient(ctx, grant.tokenEndpoint(), grant.revokeEndpoint().orElse(null)).revoke(token, CLIENT_ID);
                    ctx.log().debug("Logout: the server revoked the login");
                } catch (RuntimeException e) {
                    ctx.log().warn("Could not revoke the login at the server: ", (e instanceof AstraCliException) ? e.getMessage() : e.getClass().getSimpleName());
                    throw e;
                }
            }
        );
    }

    /** Same order as the other profile commands: {@code --profile}, then {@code ASTRA_PROFILE}, then {@code default}. */
    private ProfileName resolveProfileName() {
        return $profileName.orElseGet(() -> Optional.ofNullable(ctx.properties().useProfile())
            .map(ProfileName::parse)
            .map((p) -> p.getRight((e) -> new AstraCliException(PARSE_ISSUE, "Invalid profile name in " + ConstEnvVars.PROFILE + ": '" + e + "'")))
            .orElse(ProfileName.DEFAULT));
    }
}
