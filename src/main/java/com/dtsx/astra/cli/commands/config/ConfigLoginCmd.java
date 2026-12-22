package com.dtsx.astra.cli.commands.config;

import com.dtsx.astra.cli.commands.AbstractOperationalCmd;
import com.dtsx.astra.cli.core.CliConstants.$Env;
import com.dtsx.astra.cli.core.CliConstants.$Profile;
import com.dtsx.astra.cli.core.completions.impls.AstraEnvCompletion;
import com.dtsx.astra.cli.core.config.ProfileName;
import com.dtsx.astra.cli.core.exceptions.AstraCliException;
import com.dtsx.astra.cli.core.help.Example;
import com.dtsx.astra.cli.core.output.Hint;
import com.dtsx.astra.cli.core.output.formats.OutputHuman;
import com.dtsx.astra.cli.operations.LoginOperation;
import com.dtsx.astra.cli.operations.LoginOperation.LoginCancelled;
import com.dtsx.astra.cli.operations.LoginOperation.LoginError;
import com.dtsx.astra.cli.operations.LoginOperation.LoginRequest;
import com.dtsx.astra.cli.operations.LoginOperation.LoginResult;
import com.dtsx.astra.cli.operations.LoginOperation.LoginSuccess;
import com.dtsx.astra.cli.operations.Operation;
import com.dtsx.astra.cli.utils.ShellUtils;
import com.dtsx.astra.sdk.utils.AstraEnvironment;
import lombok.val;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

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
    command = "${cli.name} config login my-org"
)
@Example(
    comment = "Log in and set the profile as the default profile",
    command = "${cli.name} config login my-org --default"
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
    @Parameters(
        arity = "0..1",
        description = { "Unique name for the profile", SHOW_CUSTOM_DEFAULT + "the org name, else 'default'; only if no default profile exists yet" },
        paramLabel = $Profile.LABEL
    )
    public Optional<ProfileName> $profileName;

    @Option(
        names = { "-d", "--default" },
        description = "Set the created profile as the default profile. Same as 'config use <profile>'"
    )
    public boolean $setDefault;

    @Option(
        names = { "--db-endpoint" },
        description = "Databases to request access to (e.g. https://<db-id>-<region>.apps.astra.datastax.com); repeat the option or separate them with commas. All must be in the same Astra environment. Sent as RFC 8707 'resource' parameters on the login request; the consent screen can preselect or narrow them.",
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
    public Optional<String> $resource;

    @Option(
        names = { "--scope" },
        description = "Space-delimited OAuth scopes to request, e.g. \"astra:db:read astra:devops:db:read\". The consent screen can preselect or narrow them; if the granted scope differs, the CLI says so.",
        paramLabel = "SCOPES"
    )
    public Optional<String> $scope;

    @Option(
        names = { $Env.LONG, $Env.SHORT },
        description = { "Astra environment to log in to: prod, dev, or test.", SHOW_CUSTOM_DEFAULT + "inferred from --db-endpoint, else prod" },
        completionCandidates = AstraEnvCompletion.class,
        paramLabel = $Env.LABEL
    )
    public Optional<String> $env;

    @Option(
        names = { "--login-url" },
        description = "Override the Astra login URL (for internal/testing use).",
        paramLabel = "URL",
        hidden = true
    )
    public Optional<String> $loginUrl;

    @Override
    protected OutputHuman executeHuman(Supplier<LoginResult> result) {
        return switch (result.get()) {
            case LoginSuccess s -> handleSuccess(s);
            case LoginCancelled c -> handleCancelled();
            case LoginError e -> handleError(e);
        };
    }

    @Override
    protected Operation<LoginResult> mkOperation() {
        val env = $env.map(e -> AstraEnvironment.resolve(Optional.of(e), Optional.empty()));

        return new LoginOperation(ctx, ctx.gateways().mkWebLoginGateway(), new LoginRequest($loginUrl, $profileName, $setDefault, $resource, $dbEndpoints, $scope, env), ShellUtils::openURL);
    }

    private OutputHuman handleSuccess(LoginSuccess s) {
        val msg = s.isDefault()
            ? "@|bold Profile|@ %s @|bold successfully created and set as default.|@"
                  .formatted(ctx.highlight(s.profileName().unwrap()))
            : "@|bold Profile|@ %s @|bold successfully created.|@"
                  .formatted(ctx.highlight(s.profileName().unwrap()));

        val lines = new ArrayList<String>();
        lines.add(msg);

        s.grantedScope().ifPresent(granted -> {
            val requested = s.requestedScope();

            if (requested.isPresent() && !requested.get().equals(granted)) {
                lines.add("Requested scope: " + requested.get());
                lines.add("Granted scope:   " + granted);
                lines.add("The server granted a different scope than what was requested. Run 'astra config login --scope ...' again if you need a different set.");
            } else {
                ctx.log().debug("Login: granted scope: ", granted);
            }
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

    private OutputHuman handleError(LoginError e) {
        throw new AstraCliException(e.exitCode(), "@|bold,red Login error:|@ " + e.message(), e.hints());
    }
}
