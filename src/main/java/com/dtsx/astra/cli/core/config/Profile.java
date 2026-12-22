package com.dtsx.astra.cli.core.config;

import com.dtsx.astra.cli.core.models.AuthToken;
import com.dtsx.astra.cli.core.models.SessionToken;
import com.dtsx.astra.sdk.utils.AstraEnvironment;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.ToString;

import java.util.Optional;

@Getter
@ToString
@EqualsAndHashCode
public class Profile {
    private final Optional<ProfileName> name;
    private final AuthToken token;
    private final AstraEnvironment env;

    public Profile(Optional<ProfileName> name, AuthToken token, AstraEnvironment env) {
        this.name = name;
        this.token = token;
        this.env = env;
    }

    public boolean isSessionToken() {
        return token instanceof SessionToken;
    }

    public boolean isDefault() {
        return name.map(ProfileName::isDefault).orElse(false);
    }

    public boolean isReconstructedFromCreds() {
        return name.isEmpty();
    }

    public ProfileName nameOrDefault() {
        return name.orElse(ProfileName.mkUnsafe("<args_provided>"));
    }

    public boolean equalsIgnoringName(Profile other) {
        return this.token.equals(other.token) && this.env.equals(other.env);
    }
}
