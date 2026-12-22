package com.dtsx.astra.cli.commands.config;

import com.dtsx.astra.cli.commands.AbstractOperationalCmd;
import com.dtsx.astra.cli.core.config.ProfileName;
import com.dtsx.astra.cli.core.exceptions.AstraCliException;
import com.dtsx.astra.cli.core.help.Example;
import com.dtsx.astra.cli.core.output.Hint;
import com.dtsx.astra.cli.core.output.formats.OutputHuman;
import com.dtsx.astra.cli.operations.LoginOperation;
import com.dtsx.astra.cli.operations.LoginOperation.LoginRequest;
import com.dtsx.astra.cli.operations.LoginOperation.LoginResult;
import com.dtsx.astra.cli.operations.Operation;
import com.dtsx.astra.cli.utils.ShellUtils;
import lombok.val;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

import static com.dtsx.astra.cli.core.output.ExitCode.EXECUTION_CANCELLED;
import static com.dtsx.astra.cli.core.output.ExitCode.ILLEGAL_OPERATION;

@Command(
    name = "login",
    description = {
        "Log in to your Astra account",
        "",
        "Opens a browser window to authenticate with Astra Portal.",
        "",
        "The resulting credentials are written to your configuration file. Logging in again under a profile that already holds a browser login revokes the old login."
    }
)
@Example(
    comment = "Log in via browser (when no default profile exists)",
    command = "${cli.name} config login"
)
@Example(
    comment = "Log in and save under a named profile",
    command = "${cli.name} config login --name my-org"
)
@Example(
    comment = "Log in and set the profile as the default profile",
    command = "${cli.name} config login --name my-org --default"
)
@Example(
    comment = "Log in and request a specific database",
    command = "${cli.name} config login --db-endpoint https://<db-id>-<region>.apps.astra.datastax.com"
)
@Example(
    comment = "Log in and request multiple databases",
    command = "${cli.name} config login --db-endpoint https://<db-id>-<region>.apps.astra.datastax.com,https://<db-id>-<region>.apps.astra.datastax.com"
)
public class ConfigLoginCmd extends AbstractOperationalCmd<LoginResult> {
    @Option(
        names = { "--name" },
        description = "Profile name to create or overwrite. When omitted, writes to 'default' only if no default profile exists yet.",
        paramLabel = "NAME"
    )
    public Optional<ProfileName> $name = Optional.empty();

    @Option(
        names = { "-d", "--default" },
        description = "Set the created profile as the default profile. Same as 'config use <profile>'"
    )
    public boolean $setDefault = false;

    @Option(
        names = { "--db-endpoint" },
        description = "Comma-separated database endpoints (e.g. https://<db-id>-<region>.apps.astra.datastax.com) to request, all in the same Astra environment. Each is sent as a 'resource' on the login request; your choices in the browser decide what the token is granted.",
        paramLabel = "ENDPOINT",
        split = ","
    )
    public List<String> $dbEndpoints = List.of();

    @Option(
        names = { "--resource" },
        description = "RFC 8707 resource indicator sent in the authorize and token requests. Overrides --db-endpoint. No resource is sent when neither is given.",
        paramLabel = "URL",
        hidden = true
    )
    public Optional<String> $resource = Optional.empty();

    @Option(
        names = { "--scope" },
        description = "Space-delimited OAuth scopes to request, e.g. \"astra:db:read astra:devops:db:read\". Sent as the 'scope' on the login request; your choices in the browser decide what the token is granted.",
        paramLabel = "SCOPES"
    )
    public Optional<String> $scope = Optional.empty();

    @Option(
        names = { "--login-url" },
        description = "Override the Astra login URL (for internal/testing use).",
        paramLabel = "URL",
        hidden = true
    )
    public Optional<String> $loginUrl = Optional.empty();

    @Override
    protected OutputHuman executeHuman(Supplier<LoginResult> result) {
        return switch (result.get()) {
            case LoginOperation.LoginSuccess s -> handleSuccess(s);
            case LoginOperation.LoginCancelled c -> handleCancelled();
            case LoginOperation.LoginError e -> handleError(e);
        };
    }

    @Override
    protected Operation<LoginResult> mkOperation() {
        return new LoginOperation(ctx, new LoginRequest($loginUrl, $name, $setDefault, $resource, $dbEndpoints, $scope), ShellUtils::openURL);
    }

    private OutputHuman handleSuccess(LoginOperation.LoginSuccess s) {
        val msg = s.isDefault()
            ? "@|bold Profile|@ %s @|bold successfully created and set as default.|@"
                  .formatted(ctx.highlight(s.profileName().unwrap()))
            : "@|bold Profile|@ %s @|bold successfully created.|@"
                  .formatted(ctx.highlight(s.profileName().unwrap()));

        val lines = new ArrayList<String>();
        lines.add(msg);

        s.grantedScope().ifPresent(granted -> {
            s.requestedScope().ifPresentOrElse(
                requested -> {
                    if (requested.equals(granted)) {
                        lines.add("Scope: " + granted);
                    } else {
                        lines.add("Requested scope: " + requested);
                        lines.add("Granted scope:   " + granted);
                        lines.add("The server granted a different scope than what was requested. Run 'astra config login --scope ...' again if you need a different set.");
                    }
                },
                () -> lines.add("Scope: " + granted)
            );
        });

        val hints = new ArrayList<Hint>();
        if (!s.isDefault()) {
            hints.add(new Hint("Set it as the default profile:", "${cli.name} config use '" + s.profileName().unwrap() + "'"));
        }
        hints.add(new Hint("Try it out!", "${cli.name} db list"));
        hints.add(new Hint("Manage your profiles", "${cli.name} config list"));

        return OutputHuman.response(String.join("\n", lines), hints);
    }

    private OutputHuman handleCancelled() {
        throw new AstraCliException(EXECUTION_CANCELLED, "@|bold,yellow Login timed out or was cancelled.|@ No profile was saved. If your browser showed an error page instead of returning here, the login server rejected the request; re-run with --verbose for details.");
    }

    private OutputHuman handleError(LoginOperation.LoginError e) {
        throw new AstraCliException(e.exitCode(), "@|bold,red Login error:|@ " + e.message(), e.hints());
    }
}
