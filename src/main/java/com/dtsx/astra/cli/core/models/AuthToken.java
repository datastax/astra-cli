package com.dtsx.astra.cli.core.models;

import com.dtsx.astra.cli.core.CliContext;
import com.dtsx.astra.cli.core.output.Highlightable;
import com.fasterxml.jackson.annotation.JsonValue;

public sealed interface AuthToken extends Highlightable permits AstraToken, SessionToken {
    @JsonValue
    String unsafeUnwrap();

    @Override
    default String highlight(CliContext ctx) {
        return ctx.highlight(unsafeUnwrap());
    }
}
