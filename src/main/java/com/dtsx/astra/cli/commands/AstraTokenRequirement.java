package com.dtsx.astra.cli.commands;

import com.dtsx.astra.cli.core.config.Profile;
import com.dtsx.astra.cli.core.exceptions.internal.cli.CongratsYouFoundABugException;
import com.dtsx.astra.cli.core.models.AstraToken;
import lombok.RequiredArgsConstructor;

import java.util.function.Supplier;

@RequiredArgsConstructor
public final class AstraTokenRequirement implements RequiresAstraToken {
    private final Supplier<Profile> profile;

    @Override
    public boolean requiresAstraCsToken() {
        return true;
    }

    @Override
    public AstraToken astraToken() {
        if (profile.get().token() instanceof AstraToken t) {
            return t;
        }
        throw new CongratsYouFoundABugException("prelude should have refused this");
    }
}
