package com.dtsx.astra.cli.commands.db.cqlsh;

import com.dtsx.astra.cli.commands.AstraTokenRequirement;
import com.dtsx.astra.cli.commands.RequiresAstraToken;
import com.dtsx.astra.cli.core.CliConstants.$Db;
import com.dtsx.astra.cli.core.CliConstants.$Keyspace;
import com.dtsx.astra.cli.core.CliConstants.$Regions;
import com.dtsx.astra.cli.core.completions.impls.DbNamesCompletion;
import com.dtsx.astra.cli.core.datatypes.Either;
import com.dtsx.astra.cli.core.exceptions.AstraCliException;
import com.dtsx.astra.cli.core.models.DbRef;
import com.dtsx.astra.cli.core.models.RegionRef;
import com.dtsx.astra.cli.core.output.prompters.specific.DbRefPrompter;
import com.dtsx.astra.cli.operations.Operation;
import com.dtsx.astra.cli.operations.db.cqlsh.AbstractCqlshExeOperation.CqlshExecResult;
import com.dtsx.astra.cli.operations.db.cqlsh.DbCqlshStartOperation;
import com.dtsx.astra.cli.operations.db.cqlsh.DbCqlshStartOperation.CqlshRequest;
import com.dtsx.astra.cli.operations.db.cqlsh.DbCqlshStartOperation.ExecSource;
import com.dtsx.astra.cli.utils.CliUtils;
import lombok.experimental.Delegate;
import lombok.val;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParameterException;
import picocli.CommandLine.Parameters;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static com.dtsx.astra.cli.core.output.ExitCode.IO_ISSUE;
import static com.dtsx.astra.cli.utils.StringUtils.NL;

public abstract class CqlshStartImpl extends AbstractCqlshExecCmd implements RequiresAstraToken {
    @Delegate(types = RequiresAstraToken.class)
    private final AstraTokenRequirement astraReq = new AstraTokenRequirement(this::profile);

    @Parameters(
        arity = "0..1",
        completionCandidates = DbNamesCompletion.class,
        description = "The name/ID/endpoint of the Astra database to connect to",
        paramLabel = $Db.LABEL
    )
    public Optional<DbRef> $dbRef;

    @Option(
        names = { "--secure-connect-bundle", "-b" },
        description = "Path to the secure connect bundle to use for authentication instead of the database name",
        paramLabel = "PATH"
    )
    public Optional<Path> $scb;

    @Option(
        names = { $Keyspace.LONG, $Keyspace.SHORT },
        description = "Authenticate to the given keyspace",
        paramLabel = $Keyspace.LABEL
    )
    public Optional<String> $keyspace;

    @Option(
        names = { "--request-timeout" },
        description = "Request timeout in seconds",
        paramLabel = "TIMEOUT",
        defaultValue = "20"
    )
    public int $requestTimeout;

    @Option(
        names = { $Regions.LONG, $Regions.SHORT },
        description = "The region to use. Uses the db's default region if not specified.",
        paramLabel = $Regions.LABEL
    )
    private Optional<String> $regionName;

    @Parameters(
        paramLabel = "ARGS",
        description = "Verbatim arguments to pass to cqlsh directly (anything after '--' is passed through)"
    )
    public List<String> $extraArgs = List.of();

    protected abstract Optional<ExecSource> execSource();

    @Override
    protected void prelude() {
        super.prelude();

        $extraArgs = CliUtils.removeDbFromExtraArgs($extraArgs, "astra db cqlsh start my_db -- --key1 value1 --key2");

        if ($dbRef.isPresent() && $scb.isPresent()) {
            throw new ParameterException(spec.commandLine(), "Cannot use both a database name/ID/endpoint and a secure connect bundle. Please choose one method of authentication.");
        }
    }

    @Override
    protected Operation<CqlshExecResult> mkOperation(boolean captureOutput) {
        val regionRef = RegionRef.mustParse($dbRef.orElse(null), $regionName);

        return new DbCqlshStartOperation(ctx, dbGateway, downloadsGateway, new CqlshRequest(
            Either.fromOptional($scb, () -> $dbRef.orElseGet(this::promptForDb)),
            $debug,
            $encoding,
            $keyspace,
            execSource(),
            $connectTimeout,
            $requestTimeout,
            regionRef,
            profile(),
            astraToken(),
            this::readStdin,
            captureOutput
        ));
    }

    private DbRef promptForDb() {
        return DbRefPrompter.prompt(ctx, dbGateway, "Select the database to work with:", db -> db, (b) -> b.fallbackIndex(0).fix(originalArgs(), "<db>"));
    }

    private String readStdin() {
        try (val reader = new BufferedReader(new InputStreamReader(ctx.console().stdin()))) {
            val sb = new StringBuilder();
            var line = "";

            while ((line = reader.readLine()) != null) {
                if (line.trim().endsWith("\\")) {
                    sb.append(line.substring(0, line.lastIndexOf('\\')).stripTrailing());
                    sb.append(NL);
                } else {
                    sb.append(line);
                    break;
                }
            }

            return sb.toString();
        } catch (IOException e) {
            ctx.log().exception(e);

            throw new AstraCliException(IO_ISSUE, """
              @|bold,red Error: Attempted to read from standard input, but something went wrong:|@
            
              "%s"
            """.formatted(e.getMessage()));
        }
    }
}
