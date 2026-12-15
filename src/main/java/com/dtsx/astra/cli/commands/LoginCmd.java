package com.dtsx.astra.cli.commands;

import com.dtsx.astra.cli.core.config.ProfileName;
import com.dtsx.astra.cli.core.exceptions.AstraCliException;
import com.dtsx.astra.cli.core.help.Example;
import com.dtsx.astra.cli.core.output.formats.OutputHuman;
import com.dtsx.astra.cli.operations.LoginOperation;
import com.dtsx.astra.cli.operations.LoginOperation.LoginRequest;
import com.dtsx.astra.cli.operations.LoginOperation.LoginResult;
import com.dtsx.astra.cli.operations.Operation;
import lombok.val;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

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
        "The resulting credentials are written to your configuration file."
    }
)
@Example(
    comment = "Log in via browser (default)",
    command = "${cli.name} login"
)
@Example(
    comment = "Log in and save under a named profile",
    command = "${cli.name} login --name my-org"
)
@Example(
    comment = "Log in and request a specific database",
    command = "${cli.name} login --database https://<db-id>-<region>.apps.astra.datastax.com"
)
@Example(
    comment = "Log in for a database's MCP server",
    command = "${cli.name} login --database https://<db-id>-<region>.apps.astra.datastax.com --mcp"
)
public class LoginCmd extends AbstractOperationalCmd<LoginResult> {
    @Option(
        names = { "--name" },
        description = "Profile name to create or overwrite. Defaults to 'default'.",
        paramLabel = "NAME"
    )
    public Optional<ProfileName> $name = Optional.empty();

    @Option(
        names = { "--no-default" },
        description = "Do not set this profile as the default profile."
    )
    public boolean $noDefault = false;

    @Option(
        names = { "--database" },
        description = "Database endpoint (e.g. https://<db-id>-<region>.apps.astra.datastax.com) to request. Sent as the 'resource' on the login request; your choices in the browser decide what the token is granted.",
        paramLabel = "ENDPOINT"
    )
    public Optional<String> $database = Optional.empty();

    @Option(
        names = { "--mcp" },
        description = "With --database, send the database's MCP server URL as the resource instead of the database URL."
    )
    public boolean $mcp = false;

    @Option(
        names = { "--resource" },
        description = "RFC 8707 resource indicator sent in the authorize and token requests. Overrides --database. No resource is sent when neither is given.",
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
        return new LoginOperation(ctx, new LoginRequest($loginUrl, $name, !$noDefault, $resource, $database, $scope, $mcp));
    }

    private OutputHuman handleSuccess(LoginOperation.LoginSuccess s) {
        val msg = s.isDefault()
            ? "@|bold Profile|@ %s @|bold successfully created and set as default.|@"
                  .formatted(ctx.highlight(s.profileName().unwrap()))
            : "@|bold Profile|@ %s @|bold successfully created.|@"
                  .formatted(ctx.highlight(s.profileName().unwrap()));

        val lines = new java.util.ArrayList<String>();
        lines.add(msg);

        s.grantedScope().ifPresent(granted -> {
            s.requestedScope().ifPresentOrElse(
                requested -> {
                    if (requested.equals(granted)) {
                        lines.add("Scope: " + granted);
                    } else {
                        lines.add("Requested scope: " + requested);
                        lines.add("Granted scope:   " + granted);
                        lines.add("The server granted a different scope than what was requested. Run 'astra login --scope ...' again if you need a different set.");
                    }
                },
                () -> lines.add("Scope: " + granted)
            );
        });

        return OutputHuman.response(String.join("\n", lines), List.of(
            new com.dtsx.astra.cli.core.output.Hint("Try it out!", "${cli.name} db list"),
            new com.dtsx.astra.cli.core.output.Hint("Manage your profiles", "${cli.name} config list")
        ));
    }

    private OutputHuman handleCancelled() {
        throw new AstraCliException(EXECUTION_CANCELLED, "@|bold,yellow Login timed out or was cancelled.|@ No profile was saved.");
    }

    private OutputHuman handleError(LoginOperation.LoginError e) {
        throw new AstraCliException(ILLEGAL_OPERATION, "@|bold,red Login error:|@ " + e.message());
    }
}
