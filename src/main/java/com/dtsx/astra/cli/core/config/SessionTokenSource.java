package com.dtsx.astra.cli.core.config;

import com.dtsx.astra.cli.core.models.AstraToken;
import com.dtsx.astra.cli.utils.JwtUtils;
import lombok.val;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

import static com.dtsx.astra.cli.core.config.WebLoginRefresher.REFRESH_MARGIN;

/**
 * The token of a browser login, kept fresh for a command that outlives it. Whenever the token it last returned is within
 * {@link WebLoginRefresher#REFRESH_MARGIN} of the {@code exp} of the JWT, it is renewed through the {@link WebLoginRefresher}.
 * The check is local; the token endpoint is only called when a renewal is due.
 */
public class SessionTokenSource implements TokenSource {
    /** How long to leave a renewal alone after one that changed nothing, so a token endpoint that is down is not called on every request. */
    public static final Duration RETRY_AFTER_NO_RENEWAL = Duration.ofSeconds(15);

    private final WebLoginRefresher refresher;
    private final AstraConfig config;
    private final ProfileName profileName;
    private final AstraToken initial;
    private final Clock clock;

    private AstraToken current;
    private Instant retryAt = Instant.MIN;

    public SessionTokenSource(WebLoginRefresher refresher, AstraConfig config, ProfileName profileName, AstraToken token, Clock clock) {
        this.refresher = refresher;
        this.config = config;
        this.profileName = profileName;
        this.initial = token;
        this.current = token;
        this.clock = clock;
    }

    /** Whether {@code token} is the one this login had when the command started, which is what commands pass to the gateways. */
    public boolean isFor(AstraToken token) {
        return initial.equals(token);
    }

    @Override
    public synchronized AstraToken get() {
        val now = clock.instant();

        if (now.isBefore(retryAt) || !expiresWithinMargin(now)) {
            return current;
        }

        refresher.refreshIfNeeded(config, profileName);

        val renewed = tokenInConfig();

        if (renewed.equals(current)) {
            retryAt = now.plus(RETRY_AFTER_NO_RENEWAL);
        }

        return current = renewed;
    }

    @Override
    public synchronized boolean renew() {
        refresher.refreshNow(config, profileName, current);

        val renewed = tokenInConfig();
        val changed = !renewed.equals(current);

        current = renewed;
        return changed;
    }

    private boolean expiresWithinMargin(Instant now) {
        return JwtUtils.expiresAt(current.unsafeUnwrap())
            .map((exp) -> !now.isBefore(exp.minus(REFRESH_MARGIN)))
            .orElse(true); // not a readable JWT, so leave it to the stored expiry that the refresher checks
    }

    private AstraToken tokenInConfig() {
        return config.lookupProfile(profileName).map(Profile::token).orElse(current);
    }
}
