package com.dtsx.astra.cli.core.config;

import com.dtsx.astra.cli.core.models.AstraToken;

import java.util.function.Supplier;

/**
 * The token a gateway sends with each request. It is a fixed token, except for a browser login ({@link SessionTokenSource}),
 * which can be renewed while a command is still running.
 */
public interface TokenSource extends Supplier<AstraToken> {
    /**
     * Called when the server refused the token that {@link #get()} returned. Returns true if that replaced it with a new token,
     * so asking again is worthwhile.
     */
    boolean renew();

    static TokenSource constant(AstraToken token) {
        return new TokenSource() {
            @Override
            public AstraToken get() {
                return token;
            }

            @Override
            public boolean renew() {
                return false;
            }
        };
    }
}
