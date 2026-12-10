package com.dtsx.astra.cli.commands;

import com.dtsx.astra.cli.commands.config.AbstractConfigCmd;
import com.dtsx.astra.cli.core.CliConstants.$Profile;
import com.dtsx.astra.cli.core.completions.impls.AvailableProfilesCompletion;
import com.dtsx.astra.cli.core.config.ProfileName;
import com.dtsx.astra.cli.core.exceptions.AstraCliException;
import com.dtsx.astra.cli.core.help.Example;
import com.dtsx.astra.cli.core.output.Hint;
import com.dtsx.astra.cli.core.output.formats.OutputAll;
import com.dtsx.astra.cli.operations.LogoutOperation;
import com.dtsx.astra.cli.operations.LogoutOperation.*;
import com.dtsx.astra.cli.operations.Operation;
import com.dtsx.astra.cli.utils.WebLoginClient;
import lombok.val;
import picocli.CommandLine.Command;
import picocli.CommandLine.Parameters;

import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static com.dtsx.astra.cli.core.config.WebLoginRefresher.CLIENT_ID;
import static com.dtsx.astra.cli.core.output.ExitCode.ILLEGAL_OPERATION;
import static com.dtsx.astra.cli.core.output.ExitCode.PROFILE_NOT_FOUND;
import static com.dtsx.astra.cli.utils.CollectionUtils.sequencedMapOf;

@Command(
    name = "logout",
    description = {
        "Log out of an Astra session and revoke credentials",
        "",
        "The login is revoked on the server and the profile is removed from your configuration file."
    }
)
@Example(
    comment = "Log out of the default profile",
    command = "${cli.name} logout"
)
@Example(
    comment = "Log out of a specific profile",
    command = "${cli.name} logout my_profile"
)
public class LogoutCmd extends AbstractConfigCmd<LogoutResult> {
    @Parameters(
        arity = "0..1",
        description = "Profile to log out of (default: the default profile)",
        completionCandidates = AvailableProfilesCompletion.class,
        paramLabel = $Profile.LABEL
    )
    public Optional<ProfileName> $profileName;

    @Override
    public final OutputAll execute(Supplier<LogoutResult> result) {
        return switch (result.get()) {
            case LoggedOut(var removed, var revocation) -> handleLoggedOut(removed, revocation);
            case ProfileNotFound(var name) -> throwProfileNotFound(name);
            case NotABrowserLogin(var name) -> throwNotABrowserLogin(name);
        };
    }

    private OutputAll handleLoggedOut(List<ProfileName> removed, Revocation revocation) {
        val names = removed.stream().map(ctx::highlight).collect(Collectors.joining(", "));
        val noun = removed.size() == 1 ? "profile" : "profiles";

        val message = switch (revocation) {
            case REVOKED -> "Logged out. Revoked the login on the server and removed %s %s.".formatted(noun, names);
            case FAILED -> """
              Removed %s %s from this machine, but the login could not be revoked on the server.

              Its token stays valid until it expires.
            """.formatted(noun, names);
            case NOT_ATTEMPTED -> """
              Removed %s %s from this machine. The login was not revoked on the server because no revocation endpoint is stored for it.

              Its token stays valid until it expires.
            """.formatted(noun, names);
        };

        return OutputAll.response(message, sequencedMapOf(
            "removedProfiles", removed.stream().map(ProfileName::unwrap).toList(),
            "revokedOnServer", revocation == Revocation.REVOKED
        ));
    }

    private <T> T throwProfileNotFound(ProfileName name) {
        throw new AstraCliException(PROFILE_NOT_FOUND, """
          @|bold,red Error: A profile with the name '%s' could not be found.|@
        """.formatted(name), List.of(
            new Hint("See your existing profiles", "${cli.name} config list")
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
            $profileName.orElse(ProfileName.DEFAULT),
            (grant, token) -> {
                try {
                    new WebLoginClient(grant.tokenEndpoint(), grant.revokeEndpoint().orElse(null)).revoke(token, CLIENT_ID);
                    ctx.log().debug("Logout: the server revoked the login");
                } catch (AstraCliException e) {
                    ctx.log().debug("Logout: the server could not revoke the login: ", e.getMessage());
                    throw e;
                }
            }
        );
    }
}
