package com.dtsx.astra.cli.core.models;

import com.dtsx.astra.cli.core.CliContext;
import com.fasterxml.jackson.annotation.JsonValue;
import lombok.AccessLevel;
import lombok.EqualsAndHashCode;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;

@EqualsAndHashCode
@RequiredArgsConstructor(access = AccessLevel.PRIVATE)
public final class SessionToken implements AuthToken {
    private final String token;

    public static SessionToken mkUnsafe(@NonNull String token) {
        return new SessionToken(token);
    }

    @Override
    @JsonValue
    public String unsafeUnwrap() {
        return token;
    }

    @Override
    public String highlight(CliContext ctx) {
        return ctx.highlight(token);
    }

    @Override
    public String toString() {
        return token.length() > 12
            ? token.substring(0, 8) + "****" + token.substring(token.length() - 4)
            : "****";
    }
}
