package com.dtsx.astra.cli.core.config;

import com.dtsx.astra.cli.core.CliContext;
import com.dtsx.astra.cli.core.exceptions.AstraCliException;
import com.dtsx.astra.cli.core.models.AstraToken;
import com.dtsx.astra.cli.core.output.Hint;
import com.dtsx.astra.cli.utils.JwtUtils;
import com.dtsx.astra.cli.utils.WebLoginClient;
import com.dtsx.astra.cli.utils.WebLoginClient.AccessToken;
import com.dtsx.astra.cli.utils.WebLoginClient.InvalidGrantException;
import lombok.RequiredArgsConstructor;
import lombok.val;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.function.BiFunction;

import static com.dtsx.astra.cli.core.output.ExitCode.INVALID_TOKEN;

/**
 * Keeps a browser login usable without the user logging in again: renews the access token of an OAuth login profile
 * shortly before it expires, so commands never send a token that is about to be rejected.
 * <p>
 * A refresh holds {@link AstraConfig#withLock}, the same lock every config write takes, and only when one is due or the server refused the token.
 * <p>
 * The token endpoint is the one stored with the profile's login grant. The refresh request carries no {@code scope} or
 * {@code resource}: the session-service re-issues the scope recorded at login and ignores both on refresh.
 */
@RequiredArgsConstructor
public class WebLoginRefresher {
    public static final String CLIENT_ID = "astra-cli";

    /** Time buffer before token expiry to trigger a proactive refresh. */
    public static final Duration REFRESH_MARGIN = Duration.ofSeconds(60);

    /** Assumed lifetime of a renewed token when the server does not say, so renewal is retried later rather than on every command. */
    public static final Duration FALLBACK_LIFETIME = Duration.ofMinutes(15);

    private final CliContext ctx;

    /** Called with the stored token endpoint and the refresh token. */
    private final BiFunction<String, String, AccessToken> refreshCall;
    private final Clock clock;

    public static WebLoginRefresher forContext(CliContext ctx) {
        return new WebLoginRefresher(
            ctx,
            (tokenEndpoint, refreshToken) -> new WebLoginClient(ctx, tokenEndpoint, null).refresh(refreshToken, CLIENT_ID),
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

        ctx.log().debug("Web login: access token for profile ", profileName.unwrap(), " is expired or about to expire, waiting for the config lock");

        config.withLock(() -> {
            config.reload();

            if (isDue(config, profileName, minRemaining)) {
                refresh(config, profileName);
            } else {
                ctx.log().debug("Web login: profile ", profileName.unwrap(), " was already renewed by another process");
            }
        });
    }

    /**
     * Renews the profile's access token regardless of its expiry, for when the server refused {@code refused}.
     * Does nothing if the profile did not come from a browser login, or if another process has already replaced that token.
     */
    public void refreshNow(AstraConfig config, ProfileName profileName, AstraToken refused) {
        config.withLock(() -> {
            config.reload();

            if (config.lookupWebLogin(profileName).isEmpty()) {
                return;
            }

            if (config.lookupProfile(profileName).filter((p) -> !p.token().equals(refused)).isPresent()) {
                ctx.log().debug("Web login: profile ", profileName.unwrap(), " was already renewed by another process");
                return;
            }

            ctx.log().debug("Web login: the server refused the access token for profile ", profileName.unwrap(), ", renewing it");
            refresh(config, profileName);
        });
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
        } catch (InvalidGrantException e) {
            ctx.log().debug("Web login: the server rejected the refresh token for profile ", profileName.unwrap());
            throw loginExpired(profileName);
        } catch (AstraCliException e) {
            ctx.log().debug("Web login: could not renew the access token for profile ", profileName.unwrap(), " (current token still valid: ", String.valueOf(stillValid), "): ", e.getMessage());

            if (stillValid) {
                return; // the current token still works; try again on the next command
            }
            throw loginExpired(profileName, e.getMessage());
        }

        val newAccessToken = AstraToken.mkUnsafe(renewed.token()); // a session token is a JWT, which AstraToken.parse rejects

        // keep the old refresh token if the server didn't rotate it. A failure to save below must not be swallowed, since the old one is now used up
        val newRefreshToken = (renewed.refreshToken() != null) ? renewed.refreshToken() : login.refreshToken();
        val assumedExpiresAt = clock.instant().plus((renewed.expiresIn() != null) ? Duration.ofSeconds(renewed.expiresIn()) : FALLBACK_LIFETIME);
        val newExpiresAt = JwtUtils.expiresAt(renewed.token()).filter(exp -> exp.isBefore(assumedExpiresAt)).orElse(assumedExpiresAt); // never claim more than the token itself says

        config.modify((c) -> c.rotateWebTokens(login.refreshToken(), newAccessToken, newRefreshToken, newExpiresAt));
        ctx.log().debug("Web login: renewed the access token for profile ", profileName.unwrap());
    }

    private static AstraCliException loginExpired(ProfileName profileName) {
        return loginExpired(profileName, null);
    }

    /** {@code cause} is the message of the failed renewal when it was not a rejected refresh token, such as a network error. */
    private static AstraCliException loginExpired(ProfileName profileName, String cause) {
        val reason = (cause == null) ? "" : "\n\n> " + cause.replaceFirst("^@\\|bold,red Error: ", "").replaceFirst("\\|@$", "");

        return new AstraCliException(INVALID_TOKEN, """
          @|bold,red Error: Your login for profile '%s' has expired and could not be renewed.|@%s
        """.formatted(profileName.unwrap(), reason), List.of(
            new Hint("Log in again:", "${cli.name} config login" + (profileName.isDefault() ? "" : " --name " + profileName.unwrap() + " --no-default"))
        ));
    }
}
