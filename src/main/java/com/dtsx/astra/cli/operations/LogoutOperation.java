package com.dtsx.astra.cli.operations;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

import com.dtsx.astra.cli.core.config.AstraConfig;
import com.dtsx.astra.cli.core.config.AstraConfig.LoginGrant;
import com.dtsx.astra.cli.core.config.Profile;
import com.dtsx.astra.cli.core.config.ProfileName;
import com.dtsx.astra.cli.core.exceptions.AstraCliException;
import com.dtsx.astra.cli.operations.LogoutOperation.LogoutResult;
import com.dtsx.astra.cli.utils.JwtUtils;
import com.dtsx.astra.sdk.utils.AstraEnvironment;

import lombok.RequiredArgsConstructor;
import lombok.val;

/**
 * Logs out of an OAuth session: destroys the linked AstraCS token through the DevOps API, revokes the refresh token at
 * the session-service, then deletes the local profile.
 * <p>
 * The JWT {@code sub} claim is the linked AstraCS client ID, and revoking the refresh token at the session-service also
 * expires that AstraCS token (checked in {@code oauth_revoke.go} / {@code oauth_token.go}, not against a deployed server).
 * The DevOps call goes first because it needs the access token to still be valid. Neither call can stop the other or the local cleanup.
 */
@RequiredArgsConstructor
public class LogoutOperation implements Operation<LogoutResult> {
    /** The {@code sub} the session-service puts in the JWT when no AstraCS token is linked to the login. */
    private static final String NO_LINKED_TOKEN_SUB = "unminted_cli";

    private final AstraConfig config;
    private final ProfileName profileName;

    /** Revokes the given refresh or access token using the revocation endpoint stored in the given grant. */
    private final BiConsumer<LoginGrant, String> revokeCall;

    /** Destroys the AstraCS token with the given client ID through the DevOps API of the profile's environment, authenticated with the given access token. */
    private final AstraCsRevokeCall astraCsRevokeCall;

    private final Supplier<Instant> now;

    @FunctionalInterface
    public interface AstraCsRevokeCall {
        void revoke(AstraEnvironment env, String accessToken, String clientId);
    }

    public LogoutOperation(AstraConfig config, ProfileName profileName, BiConsumer<LoginGrant, String> revokeCall, AstraCsRevokeCall astraCsRevokeCall) {
        this(config, profileName, revokeCall, astraCsRevokeCall, Instant::now);
    }

    /** What happened on the server. {@code NOT_ATTEMPTED} means the call was skipped (for the AstraCS token, see {@link AstraCsSkip}). */
    public enum Revocation { REVOKED, FAILED, NOT_ATTEMPTED }

    /** Why the AstraCS token revoke was not attempted. {@code NONE} when it was attempted. */
    public enum AstraCsSkip { NONE, NO_LINKED_TOKEN, ACCESS_TOKEN_EXPIRED, UNREADABLE_ACCESS_TOKEN }

    public sealed interface LogoutResult {}
    public record ProfileNotFound(ProfileName profileName) implements LogoutResult {}
    public record NotABrowserLogin(ProfileName profileName) implements LogoutResult {}
    public record LoggedOut(List<ProfileName> removedProfiles, Revocation revocation, Revocation astraCsRevocation, AstraCsSkip astraCsSkip) implements LogoutResult {
        /** True when the AstraCS token is known to be destroyed, or the session-service revoke succeeded (which expires it server-side). */
        public boolean revokedOnServer() {
            return astraCsRevocation == Revocation.REVOKED || revocation == Revocation.REVOKED;
        }
    }

    @Override
    public LogoutResult execute() {
        val profile = config.lookupProfile(profileName);

        if (profile.isEmpty()) {
            return new ProfileNotFound(profileName);
        }

        val sharing = config.profilesSharingLogin(profileName);

        if (sharing.isEmpty()) {
            return new NotABrowserLogin(profileName);
        }

        val tokenToRevoke = config.lookupWebLogin(profileName)
            .map(AstraConfig.WebLogin::refreshToken)
            .orElseGet(() -> profile.get().token().unsafeUnwrap());

        val astraCs = revokeAstraCs(profile.get());
        val revocation = revoke(config.lookupLoginGrant(profileName), tokenToRevoke);

        config.modify((c) -> sharing.forEach(c::deleteProfile));

        return new LoggedOut(sharing, revocation, astraCs.revocation(), astraCs.skip());
    }

    private record AstraCsOutcome(Revocation revocation, AstraCsSkip skip) {}

    private AstraCsOutcome revokeAstraCs(Profile profile) {
        val accessToken = profile.token().unsafeUnwrap();

        if (JwtUtils.isExpired(accessToken, now.get())) {
            return new AstraCsOutcome(Revocation.NOT_ATTEMPTED, AstraCsSkip.ACCESS_TOKEN_EXPIRED);
        }

        val sub = JwtUtils.subject(accessToken).map(String::trim);

        if (sub.isEmpty()) {
            return new AstraCsOutcome(Revocation.NOT_ATTEMPTED, AstraCsSkip.UNREADABLE_ACCESS_TOKEN);
        }

        if (sub.get().isEmpty() || sub.get().equals(NO_LINKED_TOKEN_SUB)) {
            return new AstraCsOutcome(Revocation.NOT_ATTEMPTED, AstraCsSkip.NO_LINKED_TOKEN);
        }

        try {
            astraCsRevokeCall.revoke(profile.env(), accessToken, sub.get());
            return new AstraCsOutcome(Revocation.REVOKED, AstraCsSkip.NONE);
        } catch (RuntimeException e) { // whatever the DevOps client throws, the local cleanup must still happen
            return new AstraCsOutcome(Revocation.FAILED, AstraCsSkip.NONE);
        }
    }

    private Revocation revoke(Optional<LoginGrant> grant, String token) {
        if (grant.isEmpty() || grant.get().revokeEndpoint().isEmpty()) {
            return Revocation.NOT_ATTEMPTED;
        }

        try {
            revokeCall.accept(grant.get(), token);
            return Revocation.REVOKED;
        } catch (AstraCliException e) {
            return Revocation.FAILED;
        }
    }
}
