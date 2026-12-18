package com.dtsx.astra.cli.commands.config;

import com.dtsx.astra.cli.core.CliConstants.$Profile;
import com.dtsx.astra.cli.core.completions.impls.AvailableProfilesNoDefaultCompletion;
import com.dtsx.astra.cli.core.config.ProfileName;
import com.dtsx.astra.cli.core.datatypes.NEList;
import com.dtsx.astra.cli.core.exceptions.AstraCliException;
import com.dtsx.astra.cli.core.help.Example;
import com.dtsx.astra.cli.core.output.Hint;
import com.dtsx.astra.cli.core.output.formats.OutputAll;
import com.dtsx.astra.cli.core.output.formats.OutputHuman;
import com.dtsx.astra.cli.core.output.prompters.specific.ProfileNamePrompter;
import com.dtsx.astra.cli.operations.Operation;
import com.dtsx.astra.cli.operations.config.ConfigUseOperation;
import com.dtsx.astra.cli.operations.config.ConfigUseOperation.*;
import com.dtsx.astra.cli.utils.JwtUtils;
import lombok.val;
import picocli.CommandLine.Command;
import picocli.CommandLine.Parameters;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

import static com.dtsx.astra.cli.core.output.ExitCode.ILLEGAL_OPERATION;
import static com.dtsx.astra.cli.core.output.ExitCode.PROFILE_NOT_FOUND;
import static com.dtsx.astra.cli.utils.StringUtils.NL;

@Command(
    name = "use",
    description = "Sets an existing profile to be used as the default for all commands. Use the @|code --default|@ option when creating a new profile to set it as the default automatically."
)
@Example(
    comment = "Set an existing profile as the default",
    command = "${cli.name} config use my_profile"
)
@Example(
    comment = "Set a profile as the default when creating it",
    command = "${cli.name} config create my_profile -t @token.txt --default"
)
public class ConfigUseCmd extends AbstractConfigCmd<ConfigUseResult> {
    @Parameters(
        arity = "0..1",
        description = "Profile to set as default",
        completionCandidates = AvailableProfilesNoDefaultCompletion.class,
        paramLabel = $Profile.LABEL
    )
    public Optional<ProfileName> $profileName;

    @Override
    public final OutputAll execute(Supplier<ConfigUseResult> result) {
        return switch (result.get()) {
            case ProfileSetAsDefault(var profileName) -> mkResponse(profileName);
            case ProfileNotFound(var profileName) -> throw profileNotFound(profileName);
            case CantUseDefault() -> throwCantUseDefault();
        };
    }

    private OutputAll mkResponse(ProfileName profileName) {
        val message = "Default profile set to " + ctx.highlight(profileName) + ".";
        val response = OutputAll.response(message);

        if (!hasExpiredLogin(profileName)) {
            return response;
        }

        val note = "The login for profile '" + profileName + "' has expired. It is renewed on the next command that needs it; if that fails, run astra config login --name " + profileName + ".";

        return OutputAll.instance(() -> OutputHuman.response(message + NL + note), () -> response, () -> response);
    }

    // Client-side only, the server still validates.
    private boolean hasExpiredLogin(ProfileName profileName) {
        return config(false).lookupProfile(profileName)
            .filter(p -> p.isSessionToken() && JwtUtils.isExpired(p.token().unsafeUnwrap(), Instant.now()))
            .isPresent();
    }

    private <T> T throwCantUseDefault() {
        throw new AstraCliException(ILLEGAL_OPERATION, """
          @|bold,red Error: Cannot set the default profile to 'default'.|@
        
          Please specify a named profile to set as the default.
        """, List.of(
            new Hint("See your existing profiles", "${cli.name} config list")
        ));
    }

    @Override
    protected Operation<ConfigUseResult> mkOperation() {
        return new ConfigUseOperation(config(false), new UseConfigRequest($profileName.orElseGet(this::promptForProfileName)));
    }

    private ProfileName promptForProfileName() {
        val selected = ProfileNamePrompter.prompt(ctx, config(false).profiles(), "Select a profile to set as default",
            (list) -> {
                val notDefault = NEList.parse(list.stream().filter(p -> !p.isDefault()).toList());

                if (notDefault.isEmpty()) {
                    throw new AstraCliException(PROFILE_NOT_FOUND, """
                      @|bold,red No other (non-default) profiles found to select from|@
                    """);
                }

                return notDefault.get();
            },
            (b) -> b.fallbackIndex(0).fix(originalArgs(), "<profile>")
        );

        return ProfileName.mkUnsafe(selected);
    }
}
