package com.dtsx.astra.cli.commands;

import com.dtsx.astra.cli.core.models.AstraToken;

public interface RequiresAstraToken {
    boolean requiresAstraCsToken();
    AstraToken astraToken();
}
