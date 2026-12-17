package com.dtsx.astra.cli.commands.db.dataapi;

import com.dtsx.astra.cli.AstraCli;
import com.dtsx.astra.cli.commands.db.keyspace.AbstractPromptForKeyspaceCmd;
import com.dtsx.astra.cli.core.CliConstants.$Collection;
import com.dtsx.astra.cli.core.CliConstants.$Regions;
import com.dtsx.astra.cli.core.CliConstants.$Table;
import com.dtsx.astra.cli.core.exceptions.AstraCliException;
import com.dtsx.astra.cli.core.exceptions.internal.cli.CongratsYouFoundABugException;
import com.dtsx.astra.cli.core.exceptions.internal.cli.OptionValidationException;
import com.dtsx.astra.cli.core.models.RegionRef;
import com.dtsx.astra.cli.core.output.ExitCode;
import com.dtsx.astra.cli.core.output.formats.OutputAll;
import com.dtsx.astra.cli.core.output.formats.OutputHuman;
import com.dtsx.astra.cli.core.output.prompters.specific.CollectionNamePrompter;
import com.dtsx.astra.cli.core.output.prompters.specific.TableNamePrompter;
import com.dtsx.astra.cli.operations.Operation;
import com.dtsx.astra.cli.operations.db.dataapi.DbDataAPIExecOperation;
import com.dtsx.astra.cli.operations.db.dataapi.DbDataAPIExecOperation.*;
import com.dtsx.astra.cli.utils.CliUtils;
import com.dtsx.astra.cli.utils.CollectionUtils;
import com.dtsx.astra.cli.utils.StringUtils;
import lombok.val;
import org.jetbrains.annotations.MustBeInvokedByOverriders;
import picocli.CommandLine.ArgGroup;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

public abstract class DataAPIStartImpl extends AbstractPromptForKeyspaceCmd<DataAPIExecResult> {
    /** A login token with less than this left is renewed before it is embedded in the script the shell runs; nothing renews it there. */
    static final Duration SCRIPT_MIN_TOKEN_LIFETIME = Duration.ofMinutes(10);

    @ArgGroup(heading = "%nLanguage selectors:%n")
    public LanguageSelector $language = new LanguageSelector() {{ $node = true; }};

    public static class LanguageSelector {
        @Option(
            names = { "--node" },
            description = "Use astra-db-ts with Node.js @|faint (default)|@"
        )
        public boolean $node;

        @Option(
            names = { "--python" },
            description = "Use astrapy with Python"
        )
        public boolean $python;

        @Option(
            names = { "--ipython" },
            description = "Use astrapy with IPython"
        )
        public boolean $ipython;
    }

    @Option(
        names = { "-a", "--artifacts" },
        description = "Additional packages to include (e.g., pandas, lodash)",
        paramLabel = "PACKAGES",
        split = ","
    )
    public List<String> $packages = List.of();

    @Option(
        names = { $Regions.LONG, $Regions.SHORT },
        description = "The region to use",
        paramLabel = $Regions.LABEL
    )
    protected Optional<String> $regionName;

    @Option(
        names = { $Collection.LONG, $Collection.SHORT },
        description = "The collections to use",
        paramLabel = $Collection.LABEL,
        fallbackValue = "__prompt__",
        split = ",",
        arity = "0..1"
    )
    public List<String> $collectionNames = List.of();

    @Option(
        names = { $Table.LONG, $Table.SHORT },
        description = "The tables to use",
        paramLabel = $Table.LABEL,
        fallbackValue = "__prompt__",
        split = ",",
        arity = "0..1"
    )
    public List<String> $tableNames = List.of();

    @Parameters(
        paramLabel = "ARGS",
        description = "Verbatim arguments to pass to the underlying node/python directly (anything after '--' is passed through)"
    )
    public List<String> $extraArgs = List.of();

    protected abstract String code();

    protected abstract boolean isRepl();

    /** The token is embedded in the script handed to python or node, and nothing renews it while that runs. */
    @Override
    protected Duration minTokenLifetime() {
        return SCRIPT_MIN_TOKEN_LIFETIME;
    }

    @Override
    @MustBeInvokedByOverriders
    protected void prelude() {
        super.prelude();

        if (!ctx.properties().disableBetaWarnings()) {
            ctx.log().warn("${cli.name} db data-api commands are still in beta and may change without notice.");
        }

        $extraArgs = CliUtils.removeDbFromExtraArgs($extraArgs, "db data-api repl my_db -- -p --trace-warnings");

        val numPromptForColls = $collectionNames.stream().filter("__prompt__"::equals).count();
        val numPromptForTables = $tableNames.stream().filter("__prompt__"::equals).count();

        if (numPromptForColls > 0 && numPromptForColls != $collectionNames.size()) {
            throw new AstraCliException(ExitCode.VALIDATION_ISSUE, "@|bold,red If multiple -c flags are provided, they must all be either empty or contain an explicit collection name. You cannot mix and match.|@");
        }

        if (numPromptForTables > 0 && numPromptForTables != $tableNames.size()) {
            throw new AstraCliException(ExitCode.VALIDATION_ISSUE, "@|bold,red If multiple -t flags are provided, they must all be either empty or contain an explicit table name. You cannot mix and match.|@");
        }

        if (numPromptForColls > 0) {
            val collectionGateway = ctx.gateways().mkCollectionGateway(profile().token(), profile().env());
            $collectionNames = CollectionNamePrompter.multiPrompt(ctx, collectionGateway, $keyspaceRef, "Select the collection(s) to use", originalArgs());
        }

        if (numPromptForTables > 0) {
            val tableGateway = ctx.gateways().mkTableGateway(profile().token(), profile().env());
            $tableNames = TableNamePrompter.multiPrompt(ctx, tableGateway, $keyspaceRef, "Select the table(s) to use", originalArgs());
        }
    }

    @Override
    protected OutputHuman executeHuman(Supplier<DataAPIExecResult> resultSupplier) {
        return switch (resultSupplier.get()) {
            case Executed e -> AstraCli.exit(e.exitCode());
            case InvalidDbStatus e -> throwInvalidDbStatus(e);
            case OperationFailed e -> throwOperationFailed(e);
            case ExecutedWithOutput _ -> throw new CongratsYouFoundABugException("Should not be able to get to `executeHuman` with `ExecutedWithOutput` when output is `HUMAN`");
        };
    }

    @Override
    protected final OutputAll execute(Supplier<DataAPIExecResult> resultSupplier) {
        if (isRepl()) {
            return super.execute(resultSupplier);
        }

        return switch (resultSupplier.get()) {
            case Executed _ -> throw new CongratsYouFoundABugException("Should not be able to get to `execute` with `Executed` when output is `" + ctx.outputType() + "`");
            case ExecutedWithOutput res -> {
                val msg = "Data API executed with exit code " + res.exitCode() + ", with " + res.stdout().size() + " lines in stdout and " + res.stderr().size() + " lines in stderr.";

                yield OutputAll.response(msg, CollectionUtils.sequencedMapOf(
                    "exitCode", res.exitCode(),
                    "stdout", String.join(StringUtils.NL, res.stdout()),
                    "stderr", String.join(StringUtils.NL, res.stderr())
                ));
            }
            case InvalidDbStatus e -> throwInvalidDbStatus(e);
            case OperationFailed e -> throwOperationFailed(e);
        };
    }

    private <T> T throwInvalidDbStatus(InvalidDbStatus e) {
        throw new AstraCliException(ExitCode.STATUS_ISSUE, "Cannot start execution: database is in status " + e.status());
    }

    private <T> T throwOperationFailed(OperationFailed e) {
        throw new AstraCliException(ExitCode.IO_ISSUE, "Failed to start execution: " + e.error());
    }

    @Override
    protected Operation<DataAPIExecResult> mkOperation() {
        val regionRef = RegionRef.mustParse($dbRef, $regionName);

        return new DbDataAPIExecOperation(ctx, dbGateway, new DbDataAPIExecRequest(
            resolveLanguage(),
            $dbRef,
            regionRef,
            $keyspaceRef,
            $collectionNames,
            $tableNames,
            profile(),
            $packages,
            code(),
            $extraArgs,
            isRepl(),
            !isRepl() && ctx.outputIsNotHuman()
        ));
    }

    private Language resolveLanguage() {
        var language = Language.NODE;
        var count = 0;

        if ($language.$python) {
            language = Language.PYTHON;
            count++;
        }

        if ($language.$ipython) {
            language = Language.IPYTHON;
            count++;
        }

        if ($language.$node) {
            language = Language.NODE;
            count++;
        }

        return switch (count) {
            case 1 -> language;
            case 0 -> throw new OptionValidationException("language", "no language was selected");
            default -> throw new OptionValidationException("language", "more than one langauge was selected");
        };
    }

    @Override
    protected String dbRefPrompt() {
        return "Select the database to connect to:";
    }
}
