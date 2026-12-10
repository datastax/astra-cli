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
    comment = "Log in and scope token to a specific database",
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
        description = "Astra database endpoint to scope this login token to (e.g. https://<db-id>-<region>.apps.astra.datastax.com). The database URL is sent as the RFC 8707 resource.",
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
        description = "Space-delimited OAuth scopes to request, e.g. \"astra:db:read astra:devops:db:read\". Only sent when given. Without it, no scope is sent and the role you pick on the consent page decides.",
        paramLabel = "SCOPES"
    )
    public Optional<String> $scope = Optional.empty();

    @Option(
        names = { "--role" },
        description = "Role to request, sent as the 'role' authorize parameter. Only sent when given.",
        paramLabel = "ROLE"
    )
    public Optional<String> $role = Optional.empty();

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
        return new LoginOperation(ctx, new LoginRequest($loginUrl, $name, !$noDefault, $resource, $database, $scope, $role, $mcp));
    }

    private OutputHuman handleSuccess(LoginOperation.LoginSuccess s) {
        val msg = s.isDefault()
            ? "@|bold Profile|@ %s @|bold successfully created and set as default.|@"
                  .formatted(ctx.highlight(s.profileName().unwrap()))
            : "@|bold Profile|@ %s @|bold successfully created.|@"
                  .formatted(ctx.highlight(s.profileName().unwrap()));

        return OutputHuman.response(msg, List.of(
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
