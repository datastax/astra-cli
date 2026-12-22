package com.dtsx.astra.cli.core.models;

import com.dtsx.astra.cli.core.CliContext;
import com.dtsx.astra.cli.core.output.Highlightable;
import com.fasterxml.jackson.annotation.JsonValue;
import lombok.AccessLevel;
import lombok.EqualsAndHashCode;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;

@EqualsAndHashCode
@RequiredArgsConstructor(access = AccessLevel.PRIVATE)
public final class RefreshToken implements Highlightable {
    private final String token;

    public static RefreshToken mkUnsafe(@NonNull String token) {
        return new RefreshToken(token);
    }

    @JsonValue
    public String unsafeUnwrap() {
        return token;
    }

    @Override
    public String highlight(CliContext ctx) {
        return ctx.highlight("********");
    }

    @Override
    public String toString() {
        return "********";
    }
}
