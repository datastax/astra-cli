package com.dtsx.astra.cli.operations;

import java.util.List;
import java.util.function.BiConsumer;

import com.dtsx.astra.cli.core.config.AstraConfig;
import com.dtsx.astra.cli.core.config.ProfileName;
import com.dtsx.astra.cli.core.exceptions.AstraCliException;
import com.dtsx.astra.cli.operations.LogoutOperation.LogoutResult;
import com.dtsx.astra.sdk.utils.AstraEnvironment;

import lombok.RequiredArgsConstructor;
import lombok.val;

/**
 * Logs out of an OAuth session: revokes the token and deletes the local profile and keychain credentials.
 */
@RequiredArgsConstructor
public class LogoutOperation implements Operation<LogoutResult> {
    private final AstraConfig config;
    private final ProfileName profileName;

    /** Revokes the given refresh or access token on the given environment. */
    private final BiConsumer<AstraEnvironment, String> revokeCall;

    public sealed interface LogoutResult {}
    public record ProfileNotFound(ProfileName profileName) implements LogoutResult {}
    public record NotABrowserLogin(ProfileName profileName) implements LogoutResult {}
    public record LoggedOut(List<ProfileName> removedProfiles, boolean revokedOnServer) implements LogoutResult {}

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

        val revoked = revoke(profile.get().env(), tokenToRevoke);

        config.modify((c) -> sharing.forEach(c::deleteProfile));

        return new LoggedOut(sharing, revoked);
    }

    private boolean revoke(AstraEnvironment env, String token) {
        try {
            revokeCall.accept(env, token);
            return true;
        } catch (AstraCliException e) {
            return false;
        }
    }
}
