package com.dtsx.astra.cli.gateways.weblogin;

import com.dtsx.astra.cli.core.exceptions.AstraCliException;
import com.dtsx.astra.cli.core.models.RefreshToken;
import com.dtsx.astra.cli.core.models.SessionToken;
import com.dtsx.astra.cli.gateways.SomeGateway;
import org.jetbrains.annotations.Nullable;

import static com.dtsx.astra.cli.core.output.ExitCode.IO_ISSUE;

/**
 * Talks to the token and revocation endpoints of the authorization server, so renewal and logout share one place
 * that sends the form requests and turns OAuth errors into messages the user can act on.
 * The endpoint URLs come from the server metadata saved with the profile; nothing is hardcoded.
 */
public interface WebLoginGateway extends SomeGateway {
    /** The server answered {@code invalid_grant}: the refresh token is expired or revoked, and retrying cannot help. */
    class InvalidGrantException extends AstraCliException {
        public InvalidGrantException(String message) {
            super(IO_ISSUE, message);
        }
    }

    /** Result of a refresh. {@code expiresIn} is null when the server sent none, and {@code refreshToken} is null if it sent none. */
    record AccessToken(SessionToken token, @Nullable Long expiresIn, @Nullable RefreshToken refreshToken) {
        @Override
        public String toString() {
            return "AccessToken[expiresIn=" + expiresIn + "]"; // never print the tokens
        }
    }

    /**
     * Renews a login: trades a refresh token for a new access token. The refresh token may be rotated, so callers must save
     * {@link AccessToken#refreshToken()} when it is not null.
     *
     * @throws InvalidGrantException when the login expired or was revoked
     * @throws AstraCliException on any other failure
     */
    AccessToken refresh(String tokenUrl, RefreshToken refreshToken, String clientId);

    /**
     * Revokes a token on the server so it can no longer be used; revoking a refresh token ends the whole login.
     * A network error, HTTP 429 or a 5xx answer is retried after a short wait; any other failure is not.
     *
     * @throws AstraCliException if the server advertises no revocation endpoint, cannot be reached or does not answer with HTTP 200
     */
    void revoke(@Nullable String revokeUrl, String token, String clientId);
}
