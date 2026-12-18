package com.dtsx.astra.cli.operations;

import java.util.List;
import java.util.Optional;
import java.util.function.BiConsumer;

import com.dtsx.astra.cli.core.config.AstraConfig;
import com.dtsx.astra.cli.core.config.AstraConfig.LoginGrant;
import com.dtsx.astra.cli.core.config.ProfileName;
import com.dtsx.astra.cli.core.config.Profile;
import com.dtsx.astra.cli.operations.LogoutOperation.LogoutResult;

import lombok.RequiredArgsConstructor;
import lombok.val;

/**
 * Ends a browser login: revokes the refresh token at the session-service, then deletes the local profile (and the
 * copies of it, such as the default profile).
 * <p>
 * Per the session-service source ({@code oauth_revoke.go} / {@code oauth_token.go}), revoking the refresh token also
 * expires the linked AstraCS token. The token only stops working when the revoke succeeds ({@link Revocation#REVOKED});
 * otherwise it stays valid until it expires. Whatever the server call does, the local cleanup runs.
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
        val profileOpt = config.lookupProfile(profileName);

        if (profileOpt.isEmpty()) {
            return new ProfileNotFound(profileName);
        }

        val profile = profileOpt.get();
        if (!profile.isSessionToken()) {
            return new NotABrowserLogin(profileName);
        }

        val sharing = config.profilesSharingLogin(profileName).stream()
            .filter(pName -> config.lookupProfile(pName).map(Profile::isSessionToken).orElse(false))
            .toList();

        if (sharing.isEmpty()) {
            return new NotABrowserLogin(profileName);
        }

        val revocation = revoke(revokeCall, config.lookupLoginGrant(profileName), tokenToRevoke(config, profileName, profile));

        config.modify((c) -> sharing.forEach(c::deleteProfile));

        return new LoggedOut(sharing, revocation);
    }

    /** The token that ends the browser login saved under this profile: its refresh token, or its access token if it has none. */
    public static String tokenToRevoke(AstraConfig config, ProfileName profileName, Profile profile) {
        // read the key directly: a login saved without an expiry has a refresh token that lookupWebLogin does not return
        return config.lookupSection(profileName.unwrap())
            .flatMap((section) -> section.lookupKey(AstraConfig.REFRESH_TOKEN_KEY))
            .filter((token) -> !token.isBlank())
            .orElseGet(() -> profile.token().unsafeUnwrap());
    }

    /** Calls {@code revokeCall} with the stored grant and token, and says what happened; a failing call becomes {@link Revocation#FAILED}, not an exception. */
    public static Revocation revoke(BiConsumer<LoginGrant, String> revokeCall, Optional<LoginGrant> grant, String token) {
        if (grant.isEmpty() || grant.get().revokeEndpoint().isEmpty()) {
            return Revocation.NOT_ATTEMPTED;
        }

        try {
            revokeCall.accept(grant.get(), token);
            return Revocation.REVOKED;
        } catch (RuntimeException e) {
            return Revocation.FAILED;
        }
    }
}
