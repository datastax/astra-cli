package com.dtsx.astra.cli.commands;

import com.dtsx.astra.cli.core.CliConstants.$Env;
import com.dtsx.astra.cli.core.CliConstants.$Token;
import com.dtsx.astra.cli.core.completions.impls.AstraEnvCompletion;
import com.dtsx.astra.cli.core.config.Profile;
import com.dtsx.astra.cli.core.config.ProfileName;
import com.dtsx.astra.cli.core.datatypes.NEList;
import com.dtsx.astra.cli.core.exceptions.AstraCliException;
import com.dtsx.astra.cli.core.exceptions.internal.cli.ExecutionCancelledException;
import com.dtsx.astra.cli.core.exceptions.internal.cli.OptionValidationException;
import com.dtsx.astra.cli.core.exceptions.internal.misc.InvalidTokenException;
import com.dtsx.astra.cli.core.help.Example;
import com.dtsx.astra.cli.core.models.AstraToken;
import com.dtsx.astra.cli.core.output.Hint;
import com.dtsx.astra.cli.core.output.formats.OutputAll;
import com.dtsx.astra.cli.core.output.formats.OutputHuman;
import com.dtsx.astra.cli.core.properties.CliProperties.ConstEnvVars;
import com.dtsx.astra.cli.operations.Operation;
import com.dtsx.astra.cli.operations.SetupOperation;
import com.dtsx.astra.cli.operations.SetupOperation.*;
import com.dtsx.astra.cli.utils.StringUtils;
import com.dtsx.astra.sdk.utils.AstraEnvironment;
import lombok.val;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static com.dtsx.astra.cli.core.output.ExitCode.INVALID_TOKEN;
import static com.dtsx.astra.cli.core.output.ExitCode.UNSUPPORTED_EXECUTION;
import static com.dtsx.astra.cli.utils.StringUtils.NL;
import static com.dtsx.astra.cli.utils.StringUtils.trimIndent;
import static com.dtsx.astra.sdk.utils.AstraEnvironment.PROD;

@Command(
    name = "setup",
    description = {
        "Interactively set up the Astra CLI and create profiles",
        "",
        "See @|code ${cli.name} config create|@ for a programmatic way to create profiles without interaction."
    }
)
@Example(
    comment = "Start the interactive setup process",
    command = "${cli.name} setup"
)
public class SetupCmd extends AbstractOperationalCmd<SetupResult> {
    @Option(
        names = { $Token.LONG, $Token.SHORT },
        description = "Token to use authenticate each call. If not provided, you will be prompted for it",
        paramLabel = $Token.LABEL
    )
    public Optional<AstraToken> $token;

    @Option(
        names = { $Env.LONG, $Env.SHORT },
        description = "Astra environment the token belongs to: prod (default), dev, test, or local. Leave unset unless you were issued a non-prod token.",
        completionCandidates = AstraEnvCompletion.class,
        paramLabel = $Env.LABEL
    )
    public Optional<String> $env;

    @Option(
        names = { "--name" },
        description = "Optional name for the profile. If not provided, you will be prompted for it",
        paramLabel = "NAME"
    )
    public Optional<ProfileName> $name;

    @Override
    protected final OutputHuman executeHuman(Supplier<SetupResult> result) {
        return switch (result.get()) {
            case ProfileCreated pc -> handleProfileCreated(pc);
            case SameProfileAlreadyExists pe -> handleSameProfileAlreadyExists(pe);
            case InvalidToken(var hint) -> throwInvalidToken(hint);
            case ExplainAutocomplete _ -> explainAutocomplete();
            case ShowDocsLink _ -> showDocsLink();
        };
    }

    @Override
    protected final OutputAll execute(Supplier<SetupResult> result) {
        throw new AstraCliException(UNSUPPORTED_EXECUTION, """
          @|bold,red Error: This operation does not support outputting in the '|@@|bold,red,italic %s|@@|bold,red ' format.|@
        
          The @'!astra setup!@ command is an interactive setup command, meant to help guide you through the setup process.
        
          Use the @'!astra config create!@ command to programmatically create profiles instead.
        """.formatted(ctx.outputType()), List.of(
            new Hint("Programmatically create profiles", "${cli.name} config create [name] --token <token> [--env <env>] [--default]")
        ));
    }

    private OutputHuman handleProfileCreated(ProfileCreated result) {
        val creationMessage = NL + ((result.overwritten())
            ? "@|bold Profile|@ %s @|bold successfully overwritten.|@".formatted(ctx.highlight(result.profileName()))
            : "@|bold Profile|@ %s @|bold successfully created.|@".formatted(ctx.highlight(result.profileName())));

        if (result.isDefault()) {
            return OutputHuman.response(creationMessage + "\n\nIt has been set as the default profile.", List.of(
                new Hint("Try it out!", "${cli.name} db list"),
                new Hint("Manage your profiles", "${cli.name} config list")
            ));
        }

        return OutputHuman.response(creationMessage, List.of(
            new Hint("Set it as the default profile with:", "${cli.name} config use " + result.profileName()),
            new Hint("Explicitly use this profile in commands like:", "${cli.name} db list --profile " + result.profileName()),
            new Hint("Manage your profiles", "${cli.name} config list")
        ));
    }

    private OutputHuman handleSameProfileAlreadyExists(SameProfileAlreadyExists result) {
        return OutputHuman.response("""
          @|bold Profile|@ %s @|bold already exists with the same token and environment.|@
        
          No changes were made to your configuration.
        """.formatted(ctx.highlight(result.profileName())), List.of(
            new Hint("Manage your profiles", "${cli.name} config list"),
            new Hint("Get more information about this profile", "${cli.name} config get " + result.profileName())
        ));
    }

    private <T> T throwInvalidToken(Optional<AstraEnvironment> hint) {
        if (hint.isPresent()) {
            val currentEnvName = $env.orElse(PROD.name()).toLowerCase();
            val validEnvName = hint.get().name().toLowerCase();

            val fixAction = hint.get() == PROD
                ? "drop @'!--env!@ (prod is the default) or pass @'!--env prod!@"
                : "pass @'!--env " + validEnvName + "!@";

            throw new AstraCliException(INVALID_TOKEN, """
              @|bold,red Error: This token isn't valid for the '%s' environment — it's valid for '%s'.|@
            
              To use it, %s. The 'dev' and 'test' environments are for DataStax-internal use.
            """.formatted(currentEnvName, validEnvName, fixAction));
        }

        throw new AstraCliException(INVALID_TOKEN, """
          @|bold,red Error: The token you provided is invalid.|@
        
          The token is not a valid Astra token for the given Astra environment.
        
          If you are targeting a different environment, ensure that the right environment is set with the @'!--env!@ option.
        """);
    }

    public OutputHuman explainAutocomplete() {
        return OutputHuman.response("""
          @|bold The Astra CLI can generate shell completions for bash and zsh.|@
        
          To set up shell completions, add the following to your shell profile:
        
            @|code eval "$(${cli.path} shellenv)"|@
        
          Then restart your shell or source your profile.
        
          You can run @'!${cli.name} shellenv -h!@ for additional configuration you can apply.
        """);
    }

    private OutputHuman showDocsLink() {
        return OutputHuman.response("""
          @|bold You can find more information about the Astra CLI in the docs.|@
        
          Visit @|code %s|@ for more information.
        """.formatted(ctx.properties().cliDocsUrl()));
    }

    @Override
    protected Operation<SetupResult> mkOperation() {
        // TODO not sure if this should be here
        if ($env.isPresent() && $env.get().equalsIgnoreCase("LOCAL")) {
            throw new AstraCliException(UNSUPPORTED_EXECUTION, """
              @|bold,red Error: LOCAL environments cannot be configured via interactive setup.|@
            
              Please use @'!${cli.name} config create!@ with @'!--env local!@ and @'!--local-endpoint!@ to create a LOCAL profile.
            """, List.of(
                new Hint("Create a LOCAL profile", "${cli.name} config create <name> --token <token> --env local --local-endpoint <url>")
            ));
        }

        val resolvedEnv = $env.map(envStr -> {
            try {
                return AstraEnvironment.valueOf(envStr);
            } catch (IllegalArgumentException e) {
                throw new OptionValidationException("env", "Invalid environment: '" + envStr + "'. Expected one of: " + String.join(", ", AstraEnvironment.allValuesLower()));
            }
        });

        return new SetupOperation(
            ctx,
            ctx.gateways().mkOrgGateway(),
            new SetupRequest(
                $token,
                resolvedEnv,
                $name,
                this::assertShouldSetup,
                this::promptForNextActionIfExistingUser,
                this::assertShouldOverwriteExistingProfile,
                this::promptForToken,
                this::promptForEnv,
                this::promptForName,
                this::promptShouldSetDefault
            )
        );
    }

    private void assertShouldSetup(Path config) {
        printShouldSetupHeader(config, true, mkArgsAddendum());
        ctx.console().unsafeReadLine(ctx.colors().format("Press @!Enter!@ to continue, or use @!Ctrl+C!@ to cancel. "), false);
        ctx.console().println();
    }

    private String mkArgsAddendum() {
        if ($env.isEmpty() && $token.isEmpty()) {
            if ($name.isPresent()) {
                return "%n%n@|faint The profile will be called '%s'.|@".formatted($name.get());
            }
            return "";
        }

        return "%n%n@|faint %s will be created%s.|@".formatted(
            $name.map(n -> "Profile '" + n + "'").orElse("The profile"),
            Stream.concat(
                $token.map(t -> " with token " + t).stream(),
                $env.map(e -> " in env '" + e.toLowerCase() + "'").stream()
            ).collect(Collectors.joining(""))
        );
    }

    private record ActionOption(String label, SetupAction action) {}

    private SetupAction promptForNextActionIfExistingUser(SetupActionSelector act, Path config) {
        printShouldSetupHeader(config, false, "");

        val optionsList = new ArrayList<ActionOption>();
        optionsList.add(new ActionOption("Create a new profile", act.createProfile()));

        if (System.getenv(ConstEnvVars.COMPLETIONS_SETUP) == null && ctx.isNotWindows()) {
            optionsList.add(new ActionOption("Set up shell autocomplete", act.explainAutocomplete()));
        }

        optionsList.add(new ActionOption("View the docs", act.viewDocs()));
        optionsList.add(new ActionOption("Cancel", act.cancel()));

        val options = NEList.parse(optionsList).orElseThrow();

        val res = ctx.console().select("What would you like to do?")
            .options(options)
            .defaultOption(options.getFirst())
            .mapper(ActionOption::label)
            .fallbackFlag("")
            .fix(List.of(), "")
            .clearAfterSelection();

        return res.action();
    }

    private void printShouldSetupHeader(Path config, boolean newUser, String extra) {
        ctx.log().banner();

        if (ctx.isNotTty()) {
            throw new AstraCliException(UNSUPPORTED_EXECUTION, """
              @|bold,red Error: Cannot run setup in non-interactive mode.|@
            
              The setup process requires user interaction, but no console is available.
            
              Please use @'!${cli.name} config create!@ to programmatically create profiles instead.
            """);
        } else {
            assert ctx.console().rawConsole() != null; // not necessary, just makes the linter shut up
        }

        val prompt = """
          @|bold Welcome to the interactive Astra CLI setup!|@
        
          @|faint Your configuration file %s at|@ @|faint,italic %s|@
        """.formatted(
            (newUser) ? "will be created" : "already exists",
            config
        );

        ctx.console().println(trimIndent(prompt) + extra);
        ctx.console().println();
    }

    private void assertShouldOverwriteExistingProfile(Profile existing) {
        val prompt = """
          @|bold A profile with this name already exists with token|@ %s @|bold for environment|@ %s@|bold .|@
        
          You can use @'!${cli.name} config get %s!@ to get more information about the existing profile.
        
          Do you wish to overwrite it?
        """.formatted(
            ctx.highlight(existing.token().toString()),
            ctx.highlight(existing.env().name().toLowerCase()),
            existing.name().orElseThrow()
        );

        val shouldOverwrite = ctx.console().confirm(prompt)
            .defaultNo()
            .fallbackFlag("")
            .fix(List.of(), "")
            .clearAfterSelection();

        if (!shouldOverwrite) {
            throw new ExecutionCancelledException();
        }
    }

    private AstraToken promptForToken() {
        val prompt = ctx.colors().PURPLE_300.use("(Required)") + " Enter your Astra token (it should start with @!AstraCS!@)";

        return ctx.console().prompt(prompt)
            .mapper(input -> AstraToken.parse(input).getRight(InvalidTokenException::new))
            .echoOff((s) -> StringUtils.maskToken(ctx.colors(), s))
            .requireAnswer()
            .fallbackFlag("--token")
            .fix(originalArgs(), "--token <your_token>")
            .dontClearAfterSelection();
    }

    private AstraEnvironment promptForEnv(AstraEnvironment defaultEnv) {
        val prompt = ctx.colors().PURPLE_300.use("(Optional)") + " Enter the target Astra environment (defaults to @!prod!@)";

        return ctx.console().select(prompt)
            .options(AstraEnvironment.values())
            .defaultOption(defaultEnv)
            .mapper(e -> e.name().toLowerCase())
            .fallbackFlag("--env")
            .fix(originalArgs(), "--env <" + String.join("|", AstraEnvironment.allValuesLower()) + ">")
            .dontClearAfterSelection();
    }

    private ProfileName promptForName(String defaultName, AstraEnvironment env) {
        val envAddendum = (env != PROD)
            ? " " + ctx.highlight(env.name().toLowerCase())
            : "";

        val prompt = ctx.colors().PURPLE_300.use("(Optional)") + " Enter a name for your profile (defaults to your" + envAddendum + " org name)";

        return ctx.console().prompt(prompt)
            .mapper(ProfileName::mkUnsafe)
            .defaultOption(defaultName)
            .fallbackFlag("--name")
            .fix(originalArgs(), "--name <profile_name>")
            .dontClearAfterSelection();
    }

    private boolean promptShouldSetDefault() {
        val prompt = """
          @|bold A default profile already exists.|@
        
          Do you want to set this profile as the default instead?
        """;

        return ctx.console().confirm(prompt)
            .defaultNo()
            .fallbackFlag("")
            .fix(List.of(), "")
            .clearAfterSelection();
    }
}
