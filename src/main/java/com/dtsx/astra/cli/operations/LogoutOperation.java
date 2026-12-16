package com.dtsx.astra.cli.operations;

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

import lombok.RequiredArgsConstructor;
import lombok.val;

/**
 * Ends a browser login so a stolen config file or copied token stops working: revokes the refresh token at the
 * session-service, then deletes the local profile (and the copies of it, such as the default profile).
 * <p>
 * Revoking the refresh token at session-service also expires the linked AstraCS token (checked in
 * {@code oauth_revoke.go} / {@code oauth_token.go}, not against a deployed server).
 * The server call never stops the local cleanup.
 */
@RequiredArgsConstructor
public class LogoutOperation implements Operation<LogoutResult> {
    private final AstraConfig config;
    private final ProfileName profileName;

    /** Revokes the given refresh or access token using the revocation endpoint stored in the given grant. */
    private final BiConsumer<LoginGrant, String> revokeCall;

    /** What happened on the server. {@code NOT_ATTEMPTED} means the call was skipped (no stored endpoint). */
    public enum Revocation { REVOKED, FAILED, NOT_ATTEMPTED }

    public sealed interface LogoutResult {}
    public record ProfileNotFound(ProfileName profileName) implements LogoutResult {}
    public record NotABrowserLogin(ProfileName profileName) implements LogoutResult {}
    public record LoggedOut(List<ProfileName> removedProfiles, Revocation revocation) implements LogoutResult {
        /** True when the session-service revoke succeeded. */
        public boolean revokedOnServer() {
            return revocation == Revocation.REVOKED;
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

        val revocation = revoke(config.lookupLoginGrant(profileName), tokenToRevoke);

        config.modify((c) -> sharing.forEach(c::deleteProfile));

        return new LoggedOut(sharing, revocation);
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
