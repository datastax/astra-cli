package com.dtsx.astra.cli.commands;

import com.dtsx.astra.cli.commands.config.AbstractConfigCmd;
import com.dtsx.astra.cli.core.CliConstants.$Profile;
import com.dtsx.astra.cli.core.completions.impls.AvailableProfilesCompletion;
import com.dtsx.astra.cli.core.config.ProfileName;
import com.dtsx.astra.cli.core.exceptions.AstraCliException;
import com.dtsx.astra.cli.core.help.Example;
import com.dtsx.astra.cli.core.output.Hint;
import com.dtsx.astra.cli.core.output.formats.OutputAll;
import com.dtsx.astra.cli.gateways.token.ClientIdSecretsRevoker;
import com.dtsx.astra.cli.operations.LogoutOperation;
import com.dtsx.astra.cli.operations.LogoutOperation.*;
import com.dtsx.astra.cli.operations.Operation;
import com.dtsx.astra.cli.utils.WebLoginClient;
import lombok.val;
import picocli.CommandLine.Command;
import picocli.CommandLine.Parameters;

import java.util.ArrayList;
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
        "The linked AstraCS token is destroyed through the DevOps API, the login is revoked on the server, and the profile is removed from your configuration file."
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
            case LoggedOut r -> handleLoggedOut(r);
            case ProfileNotFound(var name) -> throwProfileNotFound(name);
            case NotABrowserLogin(var name) -> throwNotABrowserLogin(name);
        };
    }

    private OutputAll handleLoggedOut(LoggedOut r) {
        val names = r.removedProfiles().stream().map(ctx::highlight).collect(Collectors.joining(", "));
        val noun = r.removedProfiles().size() == 1 ? "profile" : "profiles";

        val lines = new ArrayList<String>();
        lines.add("Logged out. Removed %s %s from this machine.".formatted(noun, names));
        lines.add("");

        lines.add(switch (r.astraCsRevocation()) {
            case REVOKED -> "AstraCS token: destroyed through the DevOps API.";
            case FAILED -> "AstraCS token: could not be destroyed through the DevOps API.";
            case NOT_ATTEMPTED -> "AstraCS token: not destroyed through the DevOps API, " + switch (r.astraCsSkip()) {
                case NO_LINKED_TOKEN -> "this login has no linked AstraCS token.";
                case ACCESS_TOKEN_EXPIRED -> "the access token has expired.";
                case UNREADABLE_ACCESS_TOKEN, NONE -> "the linked AstraCS token could not be read from the access token.";
            };
        });

        lines.add(switch (r.revocation()) {
            case REVOKED -> "Refresh token: revoked at the login server.";
            case FAILED -> "Refresh token: could not be revoked at the login server.";
            case NOT_ATTEMPTED -> "Refresh token: not revoked at the login server, no revocation endpoint is stored for it.";
        });

        if (!r.revokedOnServer()) {
            lines.add("");
            lines.add("Its token stays valid until it expires.");
        } else if (r.astraCsRevocation() != Revocation.REVOKED) {
            lines.add("");
            lines.add("Revoking the refresh token should also expire the linked AstraCS token, but the CLI did not confirm it.");
        }

        return OutputAll.response(String.join("\n", lines), sequencedMapOf(
            "removedProfiles", r.removedProfiles().stream().map(ProfileName::unwrap).toList(),
            "revokedOnServer", r.revokedOnServer(),
            "astraCsTokenRevocation", r.astraCsRevocation().name(),
            "refreshTokenRevocation", r.revocation().name()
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
            },
            (env, accessToken, clientId) -> {
                try {
                    ClientIdSecretsRevoker.revoke(env, accessToken, clientId);
                    ctx.log().debug("Logout: the DevOps API destroyed the linked AstraCS token");
                } catch (RuntimeException e) {
                    ctx.log().debug("Logout: the DevOps API could not destroy the linked AstraCS token: ", e.getMessage());
                    throw e;
                }
            }
        );
    }
}
