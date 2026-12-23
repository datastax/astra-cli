package com.dtsx.astra.cli.gateways.weblogin;

import com.dtsx.astra.cli.core.exceptions.AstraCliException;
import com.dtsx.astra.cli.gateways.SomeGateway;

public interface WebLoginGateway extends SomeGateway {
    /**
     * Revokes a token on the server so it can no longer be used. The URL comes from the authorization server's metadata.
     *
     * @throws AstraCliException if the server cannot be reached or does not answer with HTTP 200
     */
    void revoke(String revokeUrl, String token, String clientId);
}
