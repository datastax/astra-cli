package com.dtsx.astra.cli.core.config;

import com.dtsx.astra.cli.core.CliContext;
import com.dtsx.astra.cli.core.exceptions.AstraCliException;
import com.dtsx.astra.cli.core.models.AstraToken;
import com.dtsx.astra.cli.core.output.Hint;
import com.dtsx.astra.cli.utils.WebLoginClient;
import com.dtsx.astra.cli.utils.WebLoginClient.AccessToken;
import com.dtsx.astra.sdk.utils.AstraEnvironment;
import lombok.RequiredArgsConstructor;
import lombok.val;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.function.BiFunction;

import static com.dtsx.astra.cli.core.output.ExitCode.INVALID_TOKEN;
import static com.dtsx.astra.cli.core.output.ExitCode.IO_ISSUE;

/**
 * Renews the access token of an OAuth login profile shortly before it expires.
 * <p>
 * Serializes refreshes across processes using a file lock to ensure only one process updates the stored tokens at a time.
 */
@RequiredArgsConstructor
public class WebLoginRefresher {
    public static final String CLIENT_ID = "astra-cli";
    private static final String DEFAULT_LOGIN_URL = "https://astra.datastax.com/v1/login";

    /** Time buffer before token expiry to trigger a proactive refresh. */
    static final Duration REFRESH_MARGIN = Duration.ofSeconds(60);

    private final CliContext ctx;
    private final BiFunction<AstraEnvironment, String, AccessToken> refreshCall;
    private final Clock clock;

    public static String defaultSessionBaseUrl() {
        val configured = Optional.ofNullable(System.getenv("ASTRA_LOGIN_URL")).orElse(DEFAULT_LOGIN_URL);
        return configured.replaceFirst("/v?[0-9]+/.*$", "");
    }

    public static WebLoginRefresher forContext(CliContext ctx) {
        return new WebLoginRefresher(
            ctx,
            (env, refreshToken) -> new WebLoginClient(defaultSessionBaseUrl()).refresh(refreshToken, CLIENT_ID),
            Clock.systemUTC()
        );
    }

    /** Does nothing unless the profile came from a browser login and its access token is (about to be) expired. */
    public void refreshIfNeeded(AstraConfig config, ProfileName profileName) {
        if (!isDue(config, profileName)) {
            return;
        }

        val lockFile = config.backingFile().resolveSibling(config.backingFile().getFileName() + ".lock");

        ctx.log().debug("Web login: access token for profile ", profileName.unwrap(), " is expired or about to expire, waiting for the config lock");

        try (val channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE); val ignored = channel.lock()) {
            config.reload();

            if (isDue(config, profileName)) {
                refresh(config, profileName);
            } else {
                ctx.log().debug("Web login: profile ", profileName.unwrap(), " was already renewed by another process");
            }
        } catch (IOException e) {
            throw new AstraCliException(IO_ISSUE, "@|bold,red Error: Could not lock the configuration file to renew your login: " + e.getMessage() + "|@");
        }
    }

    private boolean isDue(AstraConfig config, ProfileName profileName) {
        return config.lookupWebLogin(profileName)
            .filter((login) -> !clock.instant().isBefore(login.expiresAt().minus(REFRESH_MARGIN)))
            .isPresent();
    }

    private void refresh(AstraConfig config, ProfileName profileName) {
        val login = config.lookupWebLogin(profileName).orElseThrow();
        val env = config.lookupProfile(profileName).orElseThrow().env();
        val stillValid = clock.instant().isBefore(login.expiresAt());

        final AccessToken renewed;
        try {
            renewed = refreshCall.apply(env, login.refreshToken());
        } catch (AstraCliException e) {
            ctx.log().debug("Web login: could not renew the access token for profile ", profileName.unwrap(), " (current token still valid: ", String.valueOf(stillValid), "): ", e.getMessage());

            if (stillValid) {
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

    private static AstraCliException loginExpired(ProfileName profileName) {
        return new AstraCliException(INVALID_TOKEN, """
          @|bold,red Error: Your login for profile '%s' has expired and could not be renewed.|@
        """.formatted(profileName.unwrap()), List.of(
            new Hint("Log in again:", "${cli.name} login" + (profileName.isDefault() ? "" : " --name " + profileName.unwrap() + " --no-default"))
        ));
    }
}
