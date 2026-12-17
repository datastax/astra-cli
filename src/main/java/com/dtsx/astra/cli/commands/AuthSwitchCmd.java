package com.dtsx.astra.cli.commands;

import com.dtsx.astra.cli.core.CliConstants.$Profile;
import com.dtsx.astra.cli.core.completions.impls.AvailableProfilesCompletion;
import com.dtsx.astra.cli.core.config.ProfileName;
import com.dtsx.astra.cli.core.exceptions.AstraCliException;
import com.dtsx.astra.cli.core.help.Example;
import com.dtsx.astra.cli.core.output.Hint;
import com.dtsx.astra.cli.core.output.formats.OutputHuman;
import com.dtsx.astra.cli.operations.AuthSwitchOperation;
import com.dtsx.astra.cli.operations.AuthSwitchOperation.SwitchRequest;
import com.dtsx.astra.cli.operations.AuthSwitchOperation.SwitchResult;
import com.dtsx.astra.cli.operations.Operation;
import lombok.val;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

import static com.dtsx.astra.cli.core.output.ExitCode.EXECUTION_CANCELLED;
import static com.dtsx.astra.cli.core.output.ExitCode.ILLEGAL_OPERATION;
import static com.dtsx.astra.cli.core.output.ExitCode.PROFILE_NOT_FOUND;

@Command(
    name = "auth-switch",
    description = {
        "Switch the default profile, logging in again if expired",
        "",
        "If the profile's token is still valid, it becomes the default profile with no",
        "browser and no network call.",
        "",
        "If the token has expired, a browser window opens so you can log in and pick",
        "the organization and role, as with @|code login|@. The new token replaces the",
        "profile's token and the profile becomes the default."
    }
)
@Example(
    comment = "Switch to a profile named 'staging'",
    command = "${cli.name} auth-switch --profile staging"
)
@Example(
    comment = "Make sure the default profile has a valid login",
    command = "${cli.name} auth-switch"
)
public class AuthSwitchCmd extends AbstractOperationalCmd<SwitchResult> {

    @Option(
        names = { $Profile.LONG, $Profile.SHORT },
        description = "Profile to switch to. Defaults to 'default'.",
        completionCandidates = AvailableProfilesCompletion.class,
        paramLabel = $Profile.LABEL
    )
    public Optional<ProfileName> $profile = Optional.empty();

    @Option(
        names = { "--database" },
        description = "Database endpoint (e.g. https://<db-id>-<region>.apps.astra.datastax.com) to request. Sent as the 'resource' on the login request; your choices in the browser decide what the token is granted. Only used if a new login is needed.",
        paramLabel = "ENDPOINT"
    )
    public Optional<String> $database = Optional.empty();

    @Option(
        names = { "--login-url" },
        description = "Override the Astra login URL (for internal/testing use).",
        paramLabel = "URL",
        hidden = true
    )
    public Optional<String> $loginUrl = Optional.empty();

    @Override
    protected Operation<SwitchResult> mkOperation() {
        return new AuthSwitchOperation(ctx, new SwitchRequest($loginUrl, $profile, $database));
    }

    @Override
    protected OutputHuman executeHuman(Supplier<SwitchResult> result) {
        return switch (result.get()) {
            case AuthSwitchOperation.Switched s -> handleSwitched(s);
            case AuthSwitchOperation.ProfileNotFound p -> handleProfileNotFound(p);
            case AuthSwitchOperation.LoginCancelled c -> handleCancelled(c);
            case AuthSwitchOperation.LoginFailed f -> handleFailed(f);
        };
    }

    private OutputHuman handleSwitched(AuthSwitchOperation.Switched s) {
        val profile = ctx.highlight(s.profileName().unwrap());

        return OutputHuman.response(
            (s.loggedIn() ? "@|bold Logged in and switched to profile|@ " : "@|bold Switched to profile|@ ") + profile + "@|bold .|@"
        );
    }

    private OutputHuman handleProfileNotFound(AuthSwitchOperation.ProfileNotFound p) {
        val name = p.profileName();

        throw new AstraCliException(PROFILE_NOT_FOUND, "@|bold,red Error: Profile '%s' does not exist.|@".formatted(name.unwrap()), List.of(
            new Hint("Log in and create it:", "${cli.name} login" + (name.isDefault() ? "" : " --name " + name.unwrap())),
            new Hint("List available profiles:", "${cli.name} config list")
        ));
    }

    private OutputHuman handleCancelled(AuthSwitchOperation.LoginCancelled c) {
        throw new AstraCliException(EXECUTION_CANCELLED, "@|bold,yellow Login timed out or was cancelled.|@ Profile '%s' was not changed.".formatted(c.profileName().unwrap()));
    }

    private OutputHuman handleFailed(AuthSwitchOperation.LoginFailed f) {
        throw new AstraCliException(ILLEGAL_OPERATION, "@|bold,red Login error:|@ " + f.message());
    }
}
