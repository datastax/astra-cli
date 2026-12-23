package com.dtsx.astra.cli.gateways.weblogin;

import com.dtsx.astra.cli.core.CliContext;
import com.dtsx.astra.cli.core.exceptions.AstraCliException;
import com.dtsx.astra.cli.utils.HttpUtils;
import lombok.RequiredArgsConstructor;
import lombok.val;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import static com.dtsx.astra.cli.core.output.ExitCode.IO_ISSUE;

@RequiredArgsConstructor
public class WebLoginGatewayImpl implements WebLoginGateway {
    private final CliContext ctx;

    @Override
    public void revoke(String revokeUrl, String token, String clientId) {
        ctx.log().debug("WebLoginGateway: POST ", revokeUrl);

        try {
            val response = HttpUtils.POST_FORM(
                revokeUrl,
                List.of(Map.entry("token", token), Map.entry("client_id", clientId)),
                c -> c,
                r -> r.header("Accept", "application/json")
            );

            ctx.log().debug("WebLoginGateway: response HTTP ", String.valueOf(response.statusCode()));

            if (response.statusCode() != 200) {
                throw fail("The login server could not revoke the login (HTTP " + response.statusCode() + ").");
            }
        } catch (InterruptedException e) {
            throw fail("The login was interrupted.");
        } catch (IOException e) {
            ctx.log().exception("WebLoginGateway: network error reaching " + revokeUrl, e);
            throw fail("Could not reach the login server.");
        }
    }

    private static AstraCliException fail(String message) {
        return new AstraCliException(IO_ISSUE, "@|bold,red Error: " + message + "|@");
    }
}
