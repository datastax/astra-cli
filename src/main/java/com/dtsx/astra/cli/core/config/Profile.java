package com.dtsx.astra.cli.core.config;

import com.dtsx.astra.cli.core.models.AstraToken;
import com.dtsx.astra.sdk.utils.AstraEnvironment;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;

import java.util.Optional;

@Getter
@ToString
@EqualsAndHashCode
public class Profile {
    /** SESSION: browser-login JWT ({@code ASTRA_SESSION_TOKEN}). ASTRA_CS: AstraCS token ({@code ASTRA_DB_APPLICATION_TOKEN}). */
    public enum TokenKind { SESSION, ASTRA_CS }

    private final Optional<ProfileName> name;
    private final AstraToken token;
    private final AstraEnvironment env;
    private final TokenKind tokenKind;

    public Profile(Optional<ProfileName> name, AstraToken token, AstraEnvironment env) {
        this(name, token, env, TokenKind.ASTRA_CS);
    }

    public Profile(Optional<ProfileName> name, AstraToken token, AstraEnvironment env, TokenKind tokenKind) {
        this.name = name;
        this.token = token;
        this.env = env;
        this.tokenKind = tokenKind;
    }

    public boolean isSessionToken() {
        return tokenKind == TokenKind.SESSION;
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
