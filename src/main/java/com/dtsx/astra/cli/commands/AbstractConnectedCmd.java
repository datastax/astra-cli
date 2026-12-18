package com.dtsx.astra.cli.commands;

import com.dtsx.astra.cli.commands.AbstractConnectedCmd.ProfileSource.CustomFile;
import com.dtsx.astra.cli.commands.AbstractConnectedCmd.ProfileSource.DefaultFile;
import com.dtsx.astra.cli.commands.AbstractConnectedCmd.ProfileSource.Forced;
import com.dtsx.astra.cli.commands.AbstractConnectedCmd.ProfileSource.FromArgs;
import com.dtsx.astra.cli.core.config.AstraConfig;
import com.dtsx.astra.cli.core.config.Profile;
import com.dtsx.astra.cli.core.config.ProfileName;
import com.dtsx.astra.cli.core.config.SessionTokenSource;
import com.dtsx.astra.cli.core.config.WebLoginRefresher;
import com.dtsx.astra.cli.core.exceptions.AstraCliException;
import com.dtsx.astra.cli.core.models.AstraToken;
import com.dtsx.astra.cli.core.output.Hint;
import com.dtsx.astra.cli.core.properties.CliProperties.ConstEnvVars;
import com.dtsx.astra.cli.utils.JwtUtils;
import com.dtsx.astra.sdk.utils.AstraEnvironment;
import lombok.val;
import org.jetbrains.annotations.MustBeInvokedByOverriders;
import org.jetbrains.annotations.Nullable;
import picocli.CommandLine.ArgGroup;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static com.dtsx.astra.cli.core.output.ExitCode.ILLEGAL_OPERATION;
import static com.dtsx.astra.cli.core.output.ExitCode.INVALID_TOKEN;
import static com.dtsx.astra.cli.core.output.ExitCode.PARSE_ISSUE;
import static com.dtsx.astra.cli.core.output.ExitCode.PROFILE_NOT_FOUND;

public abstract class AbstractConnectedCmd<OpRes> extends AbstractOperationalCmd<OpRes> {
    @ArgGroup(heading = "%nConnection Options:%n", order = 100)
    private ConnectionOptions $connOpts = ConnectionOptions.EMPTY;

    private @Nullable ProfileContext cachedProfileCacheContext;
    private @Nullable AstraConfig cachedConfig;

    public sealed interface ProfileSource {
        record Forced(Profile profile) implements ProfileSource {}
        record FromArgs(AstraToken token, AstraEnvironment env) implements ProfileSource {}
        record CustomFile(Path path, ProfileName profile) implements ProfileSource {}
        record DefaultFile(ProfileName profile) implements ProfileSource {}
    }

    public record ProfileContext(Profile profile, ProfileSource source, List<ProfileName> mirrors) {}

    @MustBeInvokedByOverriders
    protected void prelude() {
        super.prelude();
        $connOpts = mergeConnectionOptions();

        failIfAstraCsTokenRequired();

        if (!ctx.properties().disableBetaWarnings() && profile().env().isLocal()) {
            ctx.log().warn("Local environments are still in beta and may change without notice.");
        }
    }

    protected boolean requiresAstraCsToken() {
        return false;
    }

    /**
     * How much lifetime a login token must have left when the command starts; a token with less is renewed first.
     * Commands that hand the token to a long-lived process raise this, since nothing renews it afterwards. The gateways renew it themselves while a command runs.
     */
    protected Duration minTokenLifetime() {
        return WebLoginRefresher.REFRESH_MARGIN;
    }

    private void failIfAstraCsTokenRequired() {
        if (!requiresAstraCsToken() || !profile().isSessionToken()) {
            return;
        }

        val names = astraCsProfileNames();

        val profilesMsg = (names.isEmpty())
            ? "No profile in your .astrarc file holds an AstraCS token."
            : "Profiles in your .astrarc file that hold an AstraCS token:\n" + names.stream().map(n -> "  - " + ctx.highlight(n)).reduce((a, b) -> a + "\n" + b).orElseThrow();

        val configFileOpt = (cachedConfig == null || cachedConfig.backingFile().equals(AstraConfig.resolveDefaultAstraConfigFile(ctx)))
            ? ""
            : " -cf " + cachedConfig.backingFile();

        val usableName = names.stream().filter(n -> !n.equals(ProfileName.DEFAULT.unwrap())).findFirst(); // 'config use' rejects 'default'

        val hint = (names.isEmpty())
            ? new Hint("Create a profile with an AstraCS token:", "${cli.name} config create <name> --token <token> [--env <env>]" + configFileOpt)
            : (usableName.isPresent())
                ? new Hint("Use a profile with an AstraCS token:", "${cli.name} config use " + usableName.get() + configFileOpt)
                : new Hint("Use the profile with an AstraCS token:", originalArgs(), "--profile " + names.getFirst());

        throw new AstraCliException(ILLEGAL_OPERATION, """
          @|bold,red Error: '%s' needs an AstraCS token, but profile '%s' holds a short-lived login token (JWT).|@

          %s
        """.formatted(
            spec.qualifiedName(" "),
            profile().nameOrDefault().unwrap(),
            profilesMsg
        ), List.of(hint));
    }

    private List<String> astraCsProfileNames() {
        var config = cachedConfig;

        if (config == null) { // only for a forced profile, which does not read a config file
            val path = AstraConfig.resolveDefaultAstraConfigFile(ctx);

            if (!Files.exists(path)) {
                return List.of();
            }

            config = AstraConfig.readAstraConfigFile(ctx, path, false);
        }

        return config.profiles().stream()
            .filter(p -> p.tokenKind() == Profile.TokenKind.ASTRA_CS)
            .map(p -> p.nameOrDefault().unwrap())
            .toList();
    }

    private ConnectionOptions mergeConnectionOptions() {
        var opts = $connOpts;

        for (var spec = this.spec.parent(); spec != null; spec = spec.parent()) {
            if (spec.userObject() instanceof AbstractConnectedCmd<?> cmd) {
                opts = opts.merge(cmd.$connOpts);
            }
        }

        return opts;
    }

    public final Profile profile() {
        return profileContext().profile();
    }

    public final ProfileContext profileContext() {
        if (cachedProfileCacheContext != null) {
            return cachedProfileCacheContext;
        }

        val source = profileSource();

        return cachedProfileCacheContext = switch (source) {
            case Forced(var p) -> new ProfileContext(p, source, List.of());
            case FromArgs(var token, var env) -> mkProfileContextFromArgs(source, token, env);
            case CustomFile(var path, var profileName) -> mkProfileContextFromConfigFile(source, path, profileName);
            case DefaultFile(var profileName) -> mkProfileContextFromConfigFile(source, null, profileName);
        };
    }

    private ProfileSource profileSource() {
        if (ctx.forceProfileForTesting().isPresent()) {
            return new Forced(ctx.forceProfileForTesting().get());
        }

        if ($connOpts.$creds != null) {
            val env = AstraEnvironment.resolve($connOpts.$creds.$env, $connOpts.$creds.$localEndpoint);
            return new FromArgs($connOpts.$creds.$token, env);
        }

        val defaultFilePath = AstraConfig.resolveDefaultAstraConfigFile(ctx);

        val defaultProfileName = Optional.ofNullable(ctx.properties().useProfile())
            .map(ProfileName::parse)
            .map((p) -> p.getRight((e) -> new AstraCliException(PARSE_ISSUE, "Invalid profile name in " + ConstEnvVars.PROFILE + ": '" + e + "'")))
            .orElse(ProfileName.DEFAULT);

        if ($connOpts.$config != null) {
            val configFile = $connOpts.$config.$configFile;
            val profileName = $connOpts.$config.$profileName.orElse(defaultProfileName);

            // the check for if it's the default file is later used to decide whether to update the completions cache or not
            if (configFile.isPresent()) {
                try {
                    return (configFile.get().toRealPath().equals(defaultFilePath.toRealPath()))
                        ? new DefaultFile(profileName)
                        : new CustomFile(configFile.get(), profileName);
                } catch (Exception e) {
                    ctx.log().exception("Error resolving real file paths for getting the config file", e);
                    return new CustomFile(configFile.get(), profileName);
                }
            }

            return new DefaultFile(profileName);
        }

        return new DefaultFile(defaultProfileName);
    }

    private ProfileContext mkProfileContextFromArgs(ProfileSource source, AstraToken token, AstraEnvironment env) {
        val profile = new Profile(Optional.empty(), token, env);
        return new ProfileContext(profile, source, List.of());
    }

    private ProfileContext mkProfileContextFromConfigFile(ProfileSource source, @Nullable Path path, ProfileName targetProfileName) {
        val config = AstraConfig.readAstraConfigFile(ctx, path, false);
        cachedConfig = config;

        val profile = resolveProfileFromConfig(config, targetProfileName);
        val mirrors = resolveMirrorProfiles(config, profile);

        return new ProfileContext(profile, source, mirrors);
    }

    private Profile resolveProfileFromConfig(AstraConfig config, ProfileName targetProfileName) {
        val profile = lookupProfileOrThrow(config, targetProfileName);

        // an AstraCS profile has nothing to renew, and a command that will refuse a login token anyway should say so without a network call
        if (!profile.isSessionToken() || requiresAstraCsToken()) {
            return profile;
        }

        val refresher = WebLoginRefresher.forContext(ctx);
        refresher.refreshIfNeeded(config, targetProfileName, minTokenLifetime());

        // the refresher reloads the config under its lock, so another process may have deleted the profile since the first lookup
        val currentProfile = lookupProfileOrThrow(config, targetProfileName);
        failIfLoginExpired(currentProfile, targetProfileName);

        ctx.gateways().useSessionLogin(new SessionTokenSource(refresher, config, targetProfileName, currentProfile.token(), Clock.systemUTC()));

        return currentProfile;
    }

    private Profile lookupProfileOrThrow(AstraConfig config, ProfileName targetProfileName) {
        val profile = config.lookupProfile(targetProfileName);

        if (profile.isEmpty()) {
            val filePath = config.backingFile();
            val isDefaultConfigFile = filePath.equals(AstraConfig.resolveDefaultAstraConfigFile(ctx));

            if (config.profiles().isEmpty()) {
                val hints = (isDefaultConfigFile)
                    ? List.of(
                        new Hint("Interactively create a new profile", "${cli.name} setup"),
                        new Hint("Programmatically create a new profile", "${cli.name} config create <name> --token <token> [--env <env>]")
                    )
                    : List.of(
                        new Hint("Interactively create a new profile (default config file only)", "${cli.name} setup"),
                        new Hint("Programmatically create a new profile", "${cli.name} config create <name> --token <token> [--env <env>] -cf " + config.backingFile())
                    );

                throw new AstraCliException(PROFILE_NOT_FOUND, """
                  @|bold,red Error: No profiles exist in your .astrarc file.|@
                
                  > Using configuration file at @'!%s!@
                """.formatted(
                    ctx.highlight(filePath)
                ), hints);
            }

            if (targetProfileName.isDefault()) {
                val MAX_PROFILES_IN_HINT = 3;

                var profileNames = config.profiles().stream()
                    .filter(p -> p.name().isPresent())
                    .map(p -> p.name().get().unwrap())
                    .limit(MAX_PROFILES_IN_HINT)
                    .toList();

                if (config.profiles().size() > MAX_PROFILES_IN_HINT) {
                    profileNames = new ArrayList<>(profileNames);
                    profileNames.add("...");
                }

                val profileNamesHint = profileNames.stream()
                    .map(n -> "'" + n + "'")
                    .reduce((a, b) -> a + "|" + b)
                    .orElse("<name>");

                val useProfileNameHint = (profileNames.size() == 1)
                    ? " " + profileNamesHint
                    : "";

                throw new AstraCliException(PROFILE_NOT_FOUND, """
                  @|bold,red Error: No default profile exists in your .astrarc file.|@
                
                  > Using configuration file at %s
                """.formatted(
                    ctx.highlight(filePath)
                ), List.of(
                    new Hint("Set a profile as default:", "${cli.name} config use" + useProfileNameHint + (isDefaultConfigFile ? "" : " -cf " + config.backingFile())),
                    new Hint("Specify a profile to use:", originalArgs(), "--profile " + profileNamesHint)
                ));
            } else {
                throw new AstraCliException(PROFILE_NOT_FOUND, """
                  @|bold,red Error: Profile '%s' does not exist in your .astrarc file.|@
                
                  > Using configuration file at %s
                """.formatted(
                    targetProfileName.unwrap(),
                    ctx.highlight(filePath)
                ), List.of(
                    new Hint("List available profiles:", "${cli.name} config list" + (isDefaultConfigFile ? "" : " -cf " + config.backingFile()))
                ));
            }
        }

        return profile.get();
    }

    // Client-side convenience only, the server still validates.
    private void failIfLoginExpired(Profile profile, ProfileName profileName) {
        if (!profile.isSessionToken() || !JwtUtils.isExpired(profile.token().unsafeUnwrap(), Instant.now())) {
            return;
        }

        throw new AstraCliException(INVALID_TOKEN, """
          @|bold,red Error: Your Astra login has expired.|@

          > Profile '%s' holds a login session that has expired and could not be renewed.
        """.formatted(
            profileName.unwrap()
        ), List.of(
            new Hint("Log in again:", "${cli.name} config login" + (profileName.isDefault() ? "" : " --name " + profileName.unwrap() + " --no-default"))
        ));
    }

    private List<ProfileName> resolveMirrorProfiles(AstraConfig config, Profile primary) {
        return config.profiles().stream()
            .filter(p -> !primary.equals(p))
            .filter(primary::equalsIgnoringName)
            .map(Profile::nameOrDefault)
            .toList();
    }
}
