package com.dtsx.astra.cli.utils;

import com.dtsx.astra.sdk.utils.AstraEnvironment;
import lombok.val;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Arrays;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Derives the MCP server URL of an Astra database from its endpoint:
 * {@code https://<db-id>-<region>.apps.<astra domain>/api/json/v1/mcp}.
 */
public final class McpResourceUrl {
    private static final String MCP_PATH = "/api/json/v1/mcp";

    private static final Pattern DB_ID_AND_REGION = Pattern.compile("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}-[0-9a-z-]+");

    private McpResourceUrl() {}

    /**
     * Only https endpoints under a known Astra apps domain are accepted, so the result can't point at an arbitrary host.
     *
     * @throws IllegalArgumentException if {@code endpoint} is not a database endpoint
     */
    public static String fromDatabaseEndpoint(String endpoint) {
        try {
            val uri = new URI(endpoint.trim());
            val host = (uri.getHost() == null) ? "" : uri.getHost().toLowerCase(Locale.ROOT);

            if ("https".equalsIgnoreCase(uri.getScheme()) && uri.getUserInfo() == null && uri.getPort() == -1 && isDatabaseHost(host)) {
                return "https://" + host + MCP_PATH;
            }
        } catch (URISyntaxException ignored) {
            // falls through to the error below
        }

        throw new IllegalArgumentException("Not a valid Astra database endpoint: '" + endpoint + "'; expected https://<db-id>-<region>.apps.<astra domain>.");
    }

    /**
     * The Astra environment whose apps domain hosts the MCP resource URL, so a login token can be stored under the
     * environment it was issued for. Falls back to PROD when the host matches no known apps domain.
     */
    public static AstraEnvironment environmentOf(String mcpResourceUrl) {
        String host;
        try {
            host = Optional.ofNullable(new URI(mcpResourceUrl).getHost()).orElse("").toLowerCase(Locale.ROOT);
        } catch (URISyntaxException e) {
            host = "";
        }
        val resolved = host;
        return Arrays.stream(AstraEnvironment.values())
            .filter(env -> resolved.endsWith(env.getAppsSuffix()))
            .findFirst()
            .orElse(AstraEnvironment.PROD);
    }

    private static boolean isDatabaseHost(String host) {
        return Arrays.stream(AstraEnvironment.values())
            .filter(env -> host.endsWith(env.getAppsSuffix()))
            .anyMatch(env -> DB_ID_AND_REGION.matcher(host.substring(0, host.length() - env.getAppsSuffix().length())).matches());
    }
}
