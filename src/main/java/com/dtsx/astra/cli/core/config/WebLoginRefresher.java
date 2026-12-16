package com.dtsx.astra.cli.core.config;

import com.dtsx.astra.cli.core.CliContext;
import com.dtsx.astra.cli.core.exceptions.AstraCliException;
import com.dtsx.astra.cli.core.models.AstraToken;
import com.dtsx.astra.cli.core.output.Hint;
import com.dtsx.astra.cli.utils.WebLoginClient;
import com.dtsx.astra.cli.utils.WebLoginClient.AccessToken;
import lombok.RequiredArgsConstructor;
import lombok.val;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.function.BiFunction;

import static com.dtsx.astra.cli.core.output.ExitCode.INVALID_TOKEN;
import static com.dtsx.astra.cli.core.output.ExitCode.IO_ISSUE;

/**
 * Keeps a browser login usable without the user logging in again: renews the access token of an OAuth login profile
 * shortly before it expires, so commands never send a token that is about to be rejected.
 * <p>
 * Serializes refreshes across processes using a file lock to ensure only one process updates the stored tokens at a time.
 * <p>
 * The token endpoint is the one stored with the profile's login grant. The refresh request carries no {@code scope} or
 * {@code resource}: the session-service re-issues the scope recorded at login and ignores both on refresh.
 */
@RequiredArgsConstructor
public class WebLoginRefresher {
    public static final String CLIENT_ID = "astra-cli";

    /** Time buffer before token expiry to trigger a proactive refresh. */
    public static final Duration REFRESH_MARGIN = Duration.ofSeconds(60);

    private final CliContext ctx;

    /** Called with the stored token endpoint and the refresh token. */
    private final BiFunction<String, String, AccessToken> refreshCall;
    private final Clock clock;

    public static WebLoginRefresher forContext(CliContext ctx) {
        return new WebLoginRefresher(
            ctx,
            (tokenEndpoint, refreshToken) -> new WebLoginClient(tokenEndpoint, null).refresh(refreshToken, CLIENT_ID),
            Clock.systemUTC()
        );
    }

    /**
     * Renews the profile's access token and rotated refresh token in the config file if it is within {@link #REFRESH_MARGIN} of expiring.
     * Does nothing for profiles that did not come from a browser login. Throws {@link AstraCliException} telling the user to log in again
     * when the token can no longer be renewed.
     */
    public void refreshIfNeeded(AstraConfig config, ProfileName profileName) {
        refreshIfNeeded(config, profileName, REFRESH_MARGIN);
    }

    /** Like {@link #refreshIfNeeded(AstraConfig, ProfileName)}, but renews any token with less than {@code minRemaining} left, for long-running commands. */
    public void refreshIfNeeded(AstraConfig config, ProfileName profileName, Duration minRemaining) {
        if (!isDue(config, profileName, minRemaining)) {
            return;
        }

        val lockFile = config.backingFile().resolveSibling(config.backingFile().getFileName() + ".lock");

        ctx.log().debug("Web login: access token for profile ", profileName.unwrap(), " is expired or about to expire, waiting for the config lock");

        try (val channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE); val ignored = channel.lock()) {
            config.reload();

            if (isDue(config, profileName, minRemaining)) {
                refresh(config, profileName);
            } else {
                ctx.log().debug("Web login: profile ", profileName.unwrap(), " was already renewed by another process");
            }
        } catch (IOException e) {
            throw new AstraCliException(IO_ISSUE, "@|bold,red Error: Could not lock the configuration file to renew your login: " + e.getMessage() + "|@");
        }
    }

    private boolean isDue(AstraConfig config, ProfileName profileName, Duration minRemaining) {
        return config.lookupWebLogin(profileName)
            .filter((login) -> !clock.instant().isBefore(login.expiresAt().minus(minRemaining)))
            .isPresent();
    }

    private void refresh(AstraConfig config, ProfileName profileName) {
        val login = config.lookupWebLogin(profileName).orElseThrow();
        val stillValid = clock.instant().isBefore(login.expiresAt());

        final AccessToken renewed;
        try {
            val grant = config.lookupLoginGrant(profileName)
                .orElseThrow(() -> new AstraCliException(INVALID_TOKEN, "No token endpoint is stored for this login."));

            renewed = refreshCall.apply(grant.tokenEndpoint(), login.refreshToken());
        } catch (AstraCliException e) {
            ctx.log().debug("Web login: could not renew the access token for profile ", profileName.unwrap(), " (current token still valid: ", String.valueOf(stillValid), "): ", e.getMessage());

            if (stillValid && !isGrantRevoked(e)) {
                return; // the current token still works; try again on the next command
            }
            throw loginExpired(profileName);
        }

        val newAccessToken = AstraToken.parse(renewed.token()).getRight((_) -> loginExpired(profileName));

        // keep the old refresh token if the server didn't rotate it. A failure to save below must not be swallowed, since the old one is now used up
        val newRefreshToken = (renewed.refreshToken() != null) ? renewed.refreshToken() : login.refreshToken();
        val newExpiresAt = clock.instant().plusSeconds(renewed.expiresIn());

        config.modify((c) -> c.rotateWebTokens(login.refreshToken(), newAccessToken, newRefreshToken, newExpiresAt));
        ctx.log().debug("Web login: renewed the access token for profile ", profileName.unwrap());
    }

    /** True when the exception message describes a permanent auth failure (the refresh grant was revoked or expired). */
    private static boolean isGrantRevoked(AstraCliException e) {
        val msg = e.getMessage();
        return msg != null && msg.contains(WebLoginClient.INVALID_GRANT_MARKER);
    }

    private static AstraCliException loginExpired(ProfileName profileName) {
        return new AstraCliException(INVALID_TOKEN, """
          @|bold,red Error: Your login for profile '%s' has expired and could not be renewed.|@
        """.formatted(profileName.unwrap()), List.of(
            new Hint("Log in again:", "${cli.name} login" + (profileName.isDefault() ? "" : " --name " + profileName.unwrap() + " --no-default"))
        ));
    }
}
