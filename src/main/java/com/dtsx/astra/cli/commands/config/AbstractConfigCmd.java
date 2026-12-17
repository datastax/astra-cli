package com.dtsx.astra.cli.commands.config;

import com.dtsx.astra.cli.commands.AbstractOperationalCmd;
import com.dtsx.astra.cli.core.CliConstants.$ConfigFile;
import com.dtsx.astra.cli.core.config.AstraConfig;
import com.dtsx.astra.cli.core.config.ProfileName;
import com.dtsx.astra.cli.core.exceptions.AstraCliException;
import com.dtsx.astra.cli.core.output.Hint;
import org.jetbrains.annotations.Nullable;
import picocli.CommandLine.Option;

import java.nio.file.Path;
import java.util.List;

import static com.dtsx.astra.cli.core.output.ExitCode.PROFILE_NOT_FOUND;

public abstract class AbstractConfigCmd<OpRes> extends AbstractOperationalCmd<OpRes> {
    @Option(
        names = { $ConfigFile.LONG, $ConfigFile.SHORT },
        description = { "The .astrarc file to work with. See @|code ${cli.name} config path -h|@ for how this is resolved.", SHOW_CUSTOM_DEFAULT + "${cli.rc-file.path}" },
        paramLabel = $ConfigFile.LABEL
    )
    private Path $configFile;

    @Nullable
    private AstraConfig cachedAstraConfig;

    public AstraConfig config(boolean createIfNotExists) {
        if (cachedAstraConfig == null) {
            this.cachedAstraConfig = AstraConfig.readAstraConfigFile(ctx, $configFile, createIfNotExists);
        }
        return cachedAstraConfig;
    }

    protected AstraCliException profileNotFound(ProfileName profileName) {
        return new AstraCliException(PROFILE_NOT_FOUND, """
          @|bold,red Error: A profile with the name '%s' could not be found.|@
        """.formatted(profileName), List.of(
            new Hint("See your existing profiles", "${cli.name} config list")
        ));
    }
}
