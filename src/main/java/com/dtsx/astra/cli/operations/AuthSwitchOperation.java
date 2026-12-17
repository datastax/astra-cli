package com.dtsx.astra.cli.operations;

import com.dtsx.astra.cli.core.CliContext;
import com.dtsx.astra.cli.core.config.AstraConfig;
import com.dtsx.astra.cli.core.config.Profile;
import com.dtsx.astra.cli.core.config.ProfileName;
import com.dtsx.astra.cli.core.config.WebLoginRefresher;
import com.dtsx.astra.cli.core.exceptions.AstraCliException;
import com.dtsx.astra.cli.operations.LoginOperation.LoginRequest;
import com.dtsx.astra.cli.operations.LoginOperation.LoginResult;
import com.dtsx.astra.cli.operations.config.ConfigUseOperation;
import com.dtsx.astra.cli.operations.config.ConfigUseOperation.UseConfigRequest;
import com.dtsx.astra.cli.utils.JwtUtils;
import com.dtsx.astra.cli.utils.ShellUtils;
import lombok.val;

import java.time.Instant;
import java.util.Optional;
import java.util.function.Function;

/**
 * Lets the user move between profiles without re-logging in when they don't have to: makes a profile the active (default) one,
 * and only goes through the browser when that profile's login has expired and could not be renewed.
 *
 * <ul>
 *   <li>If the target profile's stored token has not expired (or is an AstraCS token, which has no expiry), it is made
 *       the default profile without any network call or browser.</li>
 *   <li>Otherwise the browser login ({@link LoginOperation}) runs for that profile, so the organization
 *       and role are chosen in the browser, and the new profile becomes the default.</li>
 * </ul>
 */
public class AuthSwitchOperation implements Operation<AuthSwitchOperation.SwitchResult> {

    public record SwitchRequest(
        Optional<String> loginBaseUrl,
        /** Profile to switch to. Defaults to "default". */
        Optional<ProfileName> profileName,
        Optional<String> database
    ) {}

    public sealed interface SwitchResult {}
    public record Switched(ProfileName profileName, boolean loggedIn) implements SwitchResult {}
    public record ProfileNotFound(ProfileName profileName) implements SwitchResult {}
    public record LoginCancelled(ProfileName profileName) implements SwitchResult {}
    public record LoginFailed(ProfileName profileName, String message) implements SwitchResult {}

    private final CliContext ctx;
    private final SwitchRequest request;
    private final Function<LoginRequest, LoginResult> login;

    public AuthSwitchOperation(CliContext ctx, SwitchRequest request) {
        this(ctx, request, loginRequest -> new LoginOperation(ctx, loginRequest, ShellUtils::openURL).execute());
    }

    public AuthSwitchOperation(CliContext ctx, SwitchRequest request, Function<LoginRequest, LoginResult> login) {
        this.ctx = ctx;
        this.request = request;
        this.login = login;
    }

    @Override
    public SwitchResult execute() {
        val target = request.profileName().orElse(ProfileName.DEFAULT);
        val config = AstraConfig.readAstraConfigFile(ctx, null, false);

        val profile = config.lookupProfile(target);

        if (profile.isEmpty()) {
            return new ProfileNotFound(target);
        }

        // an AstraCS profile has nothing to renew
        if (profile.get().isSessionToken()) {
            try {
                WebLoginRefresher.forContext(ctx).refreshIfNeeded(config, target);
            } catch (AstraCliException e) {
                // the token is still valid but its login was rejected: say so, like every other command. An expired token goes to the browser below
                if (!isExpired(profile.get())) {
                    throw e;
                }
            }
        }

        val currentProfile = config.lookupProfile(target).orElse(profile.get());

        if (!isExpired(currentProfile)) {
            if (!target.isDefault()) {
                new ConfigUseOperation(config, new UseConfigRequest(target)).execute();
            }
            if (request.database().isPresent()) {
                ctx.log().info("Ignored --database: the login for profile '", target.unwrap(), "' is still valid, so no new login was needed.");
            }
            return new Switched(target, false);
        }

        ctx.log().info("Token for profile '", target.unwrap(), "' has expired and could not be renewed; opening the browser to log in again.");

        // Ask for what the expired login asked for, unless --database says otherwise.
        val previous = config.lookupLoginGrant(target);
        val resource = request.database().isPresent() ? Optional.<String>empty() : previous.flatMap(AstraConfig.LoginGrant::requestedResource);
        val scope = previous.flatMap(AstraConfig.LoginGrant::requestedScope);

        return switch (login.apply(new LoginRequest(request.loginBaseUrl(), Optional.of(target), true, resource, request.database(), scope))) {
            case LoginOperation.LoginSuccess s -> new Switched(target, true);
            case LoginOperation.LoginCancelled c -> new LoginCancelled(target);
            case LoginOperation.LoginError e -> new LoginFailed(target, e.message());
        };
    }

    /** Client-side check only; the server stays the authority on whether the token is valid. */
    private static boolean isExpired(Profile profile) {
        return profile.isSessionToken() && JwtUtils.isExpired(profile.token().unsafeUnwrap(), Instant.now());
    }
}
