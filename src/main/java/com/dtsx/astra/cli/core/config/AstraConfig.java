package com.dtsx.astra.cli.core.config;

import com.dtsx.astra.cli.commands.AbstractConnectedCmd.ProfileSource;
import com.dtsx.astra.cli.core.CliContext;
import com.dtsx.astra.cli.core.completions.ProfileLinkedCompletionsCache;
import com.dtsx.astra.cli.core.datatypes.Either;
import com.dtsx.astra.cli.core.exceptions.AstraCliException;
import com.dtsx.astra.cli.core.exceptions.internal.config.AstraConfigFileException;
import com.dtsx.astra.cli.core.models.AstraToken;
import com.dtsx.astra.cli.core.models.AuthToken;
import com.dtsx.astra.cli.core.models.RefreshToken;
import com.dtsx.astra.cli.core.models.SessionToken;
import com.dtsx.astra.cli.core.output.Hint;
import com.dtsx.astra.cli.core.parsers.ini.IniFile;
import com.dtsx.astra.cli.core.parsers.ini.IniParseException;
import com.dtsx.astra.cli.core.parsers.ini.ast.IniKVPair;
import com.dtsx.astra.cli.core.parsers.ini.ast.IniSection;
import com.dtsx.astra.cli.utils.FileUtils;
import com.dtsx.astra.cli.utils.JwtUtils;
import com.dtsx.astra.sdk.utils.AstraEnvironment;
import lombok.*;
import org.apache.commons.io.file.PathUtils;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Consumer;

import static com.dtsx.astra.cli.core.config.ProfileName.DEFAULT;
import static com.dtsx.astra.cli.core.output.ExitCode.FILE_ISSUE;
import static com.dtsx.astra.cli.utils.StringUtils.trimIndent;
import static com.dtsx.astra.sdk.utils.AstraEnvironment.LOCAL_NAME;
import static com.dtsx.astra.sdk.utils.AstraEnvironment.PROD;

@RequiredArgsConstructor(access = AccessLevel.PRIVATE)
public class AstraConfig {
    public static final String TOKEN_KEY = "ASTRA_DB_APPLICATION_TOKEN";
    public static final String SESSION_TOKEN_KEY = "ASTRA_SESSION_TOKEN";
    public static final String REFRESH_TOKEN_KEY = "ASTRA_REFRESH_TOKEN";
    public static final String TOKEN_EXPIRES_AT_KEY = "ASTRA_TOKEN_EXPIRES_AT";
    public static final String ENV_KEY = "ASTRA_ENV";
    public static final String LOCAL_ENDPOINT_KEY = "ASTRA_LOCAL_ENDPOINT";

    /** The {@code scope} the user asked for with {@code config login --scope}. Written at login only when one was given; reused when {@code config login --name <profile>} logs in again. */
    public static final String GRANT_REQUESTED_SCOPE_KEY = "ASTRA_GRANT_REQUESTED_SCOPE";

    /** The RFC 8707 {@code resource}s sent at login (the {@code --db-endpoint} URLs or {@code --resource}), space-separated. Written at login only when any were sent; reused when {@code config login --name <profile>} logs in again. */
    public static final String GRANT_REQUESTED_RESOURCE_KEY = "ASTRA_GRANT_REQUESTED_RESOURCE";

    /** The scope the server actually granted, read from the access token or the token response. Written at login when the server reports one. */
    public static final String GRANT_SCOPE_KEY = "ASTRA_GRANT_SCOPE";

    /** The audiences ({@code aud}) of the access token the server issued, space-separated; may differ from the requested resource. Written at login when the token has any. */
    public static final String GRANT_AUD_KEY = "ASTRA_GRANT_AUD";

    /** The authorization endpoint found by discovery at login. Always written at login; a profile without it has no usable grant and must log in again. */
    public static final String GRANT_AUTHORIZE_ENDPOINT_KEY = "ASTRA_GRANT_AUTHORIZE_ENDPOINT";

    /** The token endpoint found by discovery at login, used to renew the access token. Always written at login; a profile without it has no usable grant and must log in again. */
    public static final String GRANT_TOKEN_ENDPOINT_KEY = "ASTRA_GRANT_TOKEN_ENDPOINT";

    /** The revocation endpoint found by discovery at login, used by logout. Written at login only when the server advertises one; logout skips the server call without it. */
    public static final String GRANT_REVOKE_ENDPOINT_KEY = "ASTRA_GRANT_REVOKE_ENDPOINT";

    private final CliContext ctx;
    @NonNull private IniFile backingIniFile;

    @Getter
    private final Path backingFile;

    public static Path resolveDefaultAstraConfigFile(CliContext ctx) {
        return ctx.properties().rcFileLocations(ctx.isWindows()).preferred(ctx);
    }

    public static AstraConfig readAstraConfigFile(CliContext ctx, @Nullable Path maybePath, boolean createIfNotExists) {
        val path = resolvePath(ctx, maybePath, createIfNotExists);

        try {
            val iniFile = IniFile.readFile(path);
            val config = new AstraConfig(ctx, iniFile, path);
            config.profiles(); // validate all sections eagerly and populate cache
            return config;
        } catch (IniParseException e) {
            throw new AstraConfigFileException(e.getMessage(), path);
        } catch (IOException e) {
            throw new AstraConfigFileException("Error opening config file: " + e.getMessage(), path);
        }
    }

    private static @NotNull Path resolvePath(CliContext ctx, @Nullable Path path, boolean createIfNotExists) {
        val usingDefault = path == null;

        if (usingDefault) {
            path = resolveDefaultAstraConfigFile(ctx);
        }

        if (createIfNotExists) {
            FileUtils.createFileIfNotExists(path, null);
        }

        if (!Files.exists(path)) {
            if (usingDefault) {
                throw new AstraCliException(FILE_ISSUE, """
                  @|bold,red Error: The default configuration file (%s) does not exist.|@
                
                  Please run @'!${cli.name} setup!@ to create the default configuration file, and set up your Astra credentials.
                
                  Alternatively, you can specify credentials via the @'!--config-file!@ or @'!--token!@ options.
                """.formatted(path), List.of(
                    new Hint("Interactively set up your configuration file", "${cli.name} setup"),
                    new Hint("Programmatically set up your configuration file", "${cli.name} config create [name] --token <token> [--env <env>]"),
                    new Hint("Example custom config file usage", "${cli.name} db list --config-file ~/.custom_astrarc")
                ));
            } else {
                throw new AstraCliException(FILE_ISSUE, """
                  @|bold,red Error: The given configuration file at %s could not be found.|@
                
                  Please ensure that the file exists, or create it if it does not.
                """.formatted(path));
            }
        }

        return path;
    }

    private static Profile mkProfileFromSection(IniSection section, Path configFile) {
        val profileName = ProfileName.parse(section.name())
            .getRight(msg ->
                new AstraConfigFileException(invalidProfileMsg(section.name(), "Error parsing profile name: " + msg), configFile)
            );

        val useAppToken = section.lookupKey(TOKEN_KEY).isPresent();

        val tokenStr = section.lookupKey(useAppToken ? TOKEN_KEY : SESSION_TOKEN_KEY)
            .orElseThrow(() ->
                new AstraConfigFileException(invalidProfileMsg(section.name(), "Missing required key @'!" + TOKEN_KEY + "!@ or @'!" + SESSION_TOKEN_KEY + "!@"), configFile)
            );

        // a session token is a JWT, which AstraToken.parse rejects (it only accepts AstraCS: tokens)
        val token = (useAppToken)
            ? (AuthToken) AstraToken.parse(tokenStr).getRight(msg ->
                new AstraConfigFileException(invalidProfileMsg(section.name(), "Error parsing @'!" + TOKEN_KEY + "!@: " + msg), configFile)
            )
            : SessionToken.mkUnsafe(tokenStr);

        val env = lookupEnvironment(section)
            .getRight(msg ->
                new AstraConfigFileException(invalidProfileMsg(section.name(), msg), configFile)
            );

        return new Profile(Optional.of(profileName), token, env);
    }

    private static String invalidProfileMsg(String profileName, String issue) {
        return trimIndent("""
          Failed to parse the profile @'!%s!@:
        
          "%s"
        
          You can fix this by manually editing the configuration file to resolve the issue.
        
          Use @'!${cli.name} config path!@ to get the path to the configuration file.
        """.formatted(profileName, issue));
    }

    private static Either<String, AstraEnvironment> lookupEnvironment(IniSection section) {
        val rawEnv = section.lookupKey(ENV_KEY).orElse(PROD.name());

        if (!rawEnv.equalsIgnoreCase(LOCAL_NAME)) {
            try {
                return Either.pure(AstraEnvironment.valueOf(rawEnv));
            } catch (IllegalArgumentException e) {
                return Either.left("Error parsing @'!" + ENV_KEY + "!@: Got '" + rawEnv + "', expected one of (" + String.join("|", AstraEnvironment.allValuesLower()) + ")");
            }
        }

        val endpoint = section.lookupKey(LOCAL_ENDPOINT_KEY);

        if (endpoint.isEmpty()) {
            return Either.left("Using a LOCAL environment requires @'!" + LOCAL_ENDPOINT_KEY + "!@ to be set");
        }

        return Either.pure(AstraEnvironment.local(endpoint.get()));
    }

    private List<Profile> cachedProfiles;

    public List<Profile> profiles() {
        if (cachedProfiles == null) {
            cachedProfiles = backingIniFile.getSections().stream()
                .map(section -> mkProfileFromSection(section, backingFile))
                .toList();
        }
        return cachedProfiles;
    }

    public boolean profileExists(ProfileName profileName) {
        return profiles().stream()
            .anyMatch(p -> p.nameOrDefault().equals(profileName));
    }

    public Optional<Profile> lookupProfile(ProfileName profileName) {
        val matching = profiles().stream()
            .filter(p -> p.nameOrDefault().equals(profileName))
            .toList();

        if (matching.isEmpty()) {
            return Optional.empty();
        }

        if (matching.size() > 1) {
            throw new AstraConfigFileException(trimIndent("""
              Multiple profiles found for name @'!%s!@. Please ensure profile names are unique.
 
              You can fix this by either
              - Manually editing the configuration file to remove duplicates, or
              - Running @'!%s!@ to delete all profiles with this name, then re-create the profile correctly.
            """.formatted(
                profileName,
                "${cli.name} config delete '" + profileName.unwrap() + "'"
            )), backingFile);
        }

        return Optional.of(matching.getFirst());
    }

    public Optional<IniSection> lookupSection(String sectionName) {
        return backingIniFile.getSections().stream()
            .filter(s -> s.name().equals(sectionName))
            .findFirst();
    }

    /** What is needed to renew the access token of a profile that was created by a browser login. */
    public record WebLogin(Instant expiresAt, RefreshToken refreshToken) {
        @Override
        public String toString() {
            return "WebLogin[expiresAt=" + expiresAt + ", refreshToken=<hidden>]";
        }
    }

    public Optional<WebLogin> lookupWebLogin(ProfileName profileName) {
        return lookupSection(profileName.unwrap())
            .flatMap((section) -> {
                // a login whose server sent no expires_in stores no expiry, but the access token itself carries one
                val expiresAt = section.lookupKey(TOKEN_EXPIRES_AT_KEY).flatMap(AstraConfig::parseEpochSeconds)
                    .or(() -> section.lookupKey(SESSION_TOKEN_KEY).flatMap(JwtUtils::expiresAt));
                val refreshToken = section.lookupKey(REFRESH_TOKEN_KEY).filter(r -> !r.isBlank());

                if (expiresAt.isEmpty() || refreshToken.isEmpty()) {
                    return Optional.empty();
                }
                return Optional.of(new WebLogin(expiresAt.get(), RefreshToken.mkUnsafe(refreshToken.get())));
            });
    }

    /**
     * What a browser login asked for and what the authorization server granted, kept apart from the tokens so the token
     * storage can change without touching it. {@code aud} is what the server returned, which need not equal {@code requestedResources}.
     */
    public record LoginGrant(
        Optional<String> requestedScope,
        List<String> requestedResources,
        Optional<String> scope,
        List<String> aud,
        String authorizeEndpoint,
        String tokenEndpoint,
        Optional<String> revokeEndpoint
    ) {}

    /** Empty for profiles saved before the grant was recorded, or that were not created by a browser login. */
    public Optional<LoginGrant> lookupLoginGrant(ProfileName profileName) {
        return lookupSection(profileName.unwrap()).flatMap((section) -> {
            val authorizeEndpoint = section.lookupKey(GRANT_AUTHORIZE_ENDPOINT_KEY).filter(v -> !v.isBlank());
            val tokenEndpoint = section.lookupKey(GRANT_TOKEN_ENDPOINT_KEY).filter(v -> !v.isBlank());

            if (authorizeEndpoint.isEmpty() || tokenEndpoint.isEmpty()) {
                return Optional.empty();
            }

            return Optional.of(new LoginGrant(
                section.lookupKey(GRANT_REQUESTED_SCOPE_KEY).filter(v -> !v.isBlank()),
                section.lookupKey(GRANT_REQUESTED_RESOURCE_KEY).filter(v -> !v.isBlank()).map(v -> List.of(v.trim().split("\\s+"))).orElse(List.of()),
                section.lookupKey(GRANT_SCOPE_KEY).filter(v -> !v.isBlank()),
                section.lookupKey(GRANT_AUD_KEY).filter(v -> !v.isBlank()).map(v -> List.of(v.trim().split("\\s+"))).orElse(List.of()),
                authorizeEndpoint.get(),
                tokenEndpoint.get(),
                section.lookupKey(GRANT_REVOKE_ENDPOINT_KEY).filter(v -> !v.isBlank())
            ));
        });
    }

    /**
     * Every browser-login profile that holds the same login as {@code profileName}, itself included, since
     * {@link ProfileModificationCtx#setDefault} makes a copy under a second name. Empty if it isn't a browser login.
     */
    public List<ProfileName> profilesSharingLogin(ProfileName profileName) {
        val target = lookupSection(profileName.unwrap()).filter(this::isWebLogin);

        if (target.isEmpty()) {
            return List.of();
        }
        val secret = loginSecret(target.get());

        return backingIniFile.getSections().stream()
            .filter(this::isWebLogin)
            .filter((s) -> secret.equals(loginSecret(s)))
            .map((s) -> ProfileName.mkUnsafe(s.name()))
            .toList();
    }

    private boolean isWebLogin(IniSection section) {
        return section.lookupKey(TOKEN_KEY).isEmpty()
            && (section.lookupKey(TOKEN_EXPIRES_AT_KEY).isPresent()
                || section.lookupKey(SESSION_TOKEN_KEY).isPresent()
                || section.lookupKey(REFRESH_TOKEN_KEY).isPresent());
    }

    /** What identifies a login: its refresh token, or its session token. */
    private String loginSecret(IniSection section) {
        return section.lookupKey(REFRESH_TOKEN_KEY).filter(r -> !r.isBlank())
            .or(() -> section.lookupKey(SESSION_TOKEN_KEY))
            .orElse("");
    }

    private static Optional<Instant> parseEpochSeconds(String raw) {
        try {
            return Optional.of(Instant.ofEpochSecond(Long.parseLong(raw.trim())));
        } catch (NumberFormatException | DateTimeException e) {
            return Optional.empty();
        }
    }

    /** Re-reads the config file, for when another CLI process may have changed it since it was first read. */
    public void reload() {
        try {
            backingIniFile = IniFile.readFile(backingFile);
            cachedProfiles = null;
            profiles(); // validate eagerly, like readAstraConfigFile
        } catch (IniParseException e) {
            throw new AstraConfigFileException(e.getMessage(), backingFile);
        } catch (IOException e) {
            throw new AstraConfigFileException("Error opening config file: " + e.getMessage(), backingFile);
        }
    }

    private static final ThreadLocal<Set<Path>> HELD_LOCKS = ThreadLocal.withInitial(HashSet::new);

    /**
     * Runs {@code action} holding an exclusive lock on a {@code .lock} file next to the config file, so concurrent CLI processes
     * take turns. The lock is a file of its own because {@link #modify} replaces the config file, which would orphan a lock on it.
     * Re-entrant within a thread, so an action may call {@link #modify}. Plain reads do not take the lock.
     */
    public void withLock(Runnable action) {
        val lockFile = backingFile.resolveSibling(backingFile.getFileName() + ".lock");

        if (!HELD_LOCKS.get().add(lockFile)) {
            action.run();
            return;
        }

        try (val channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE); val ignored = channel.lock()) {
            action.run();
        } catch (IOException e) {
            throw new AstraConfigFileException("Error locking config file: " + e.getMessage(), backingFile);
        } finally {
            HELD_LOCKS.get().remove(lockFile);
        }
    }

    /** Applies the changes under {@link #withLock}, on top of whatever is on disk now rather than what this instance read earlier. */
    public void modify(Consumer<ProfileModificationCtx> consumer) {
        withLock(() -> {
            reload();
            doModify(consumer);
        });
    }

    private void doModify(Consumer<ProfileModificationCtx> consumer) {
        val modCtx = new ProfileModificationCtx();
        consumer.accept(modCtx);

        // apply all transforms to a working copy of the ini so the original stays untouched until write succeeds
        val newIni = backingIniFile.copy();
        for (val transform : modCtx.iniTransforms) {
            transform.accept(newIni);
        }

        Path tempFile = null;
        try {
            tempFile = Files.createTempFile(".astrarc_tmp", null);
            newIni.writeToFile(tempFile);
            FileUtils.atomicMove(tempFile, backingFile);
            tempFile = null;
        } catch (IOException e) {
            throw new AstraConfigFileException("Error writing config file: " + e.getMessage(), backingFile);
        } finally {
            if (tempFile != null) {
                try { Files.deleteIfExists(tempFile); } catch (IOException ignored) {}
            }
        }

        backingIniFile = newIni;
        cachedProfiles = null;

        for (val cacheOp : modCtx.cacheOps) {
            cacheOp.run();
        }
    }

    public class ProfileModificationCtx {
        private final List<Consumer<IniFile>> iniTransforms = new ArrayList<>();
        private final List<Runnable> cacheOps = new ArrayList<>();

        public void createProfile(ProfileName name, AstraToken token, AstraEnvironment env) {
            createProfile(name, token, env, Optional.empty());
        }

        /**
         * Creates a profile holding the access token of a browser login, plus its refresh token and expiry.
         */
        public void createWebProfile(ProfileName name, SessionToken accessToken, RefreshToken refreshToken, Instant expiresAt, AstraEnvironment env) {
            iniTransforms.add(ini -> {
                ini.addSection(name.unwrap(), new TreeMap<>() {{
                    put(SESSION_TOKEN_KEY, accessToken.unsafeUnwrap());
                    put(REFRESH_TOKEN_KEY, refreshToken.unsafeUnwrap());
                    put(TOKEN_EXPIRES_AT_KEY, String.valueOf(expiresAt.getEpochSecond()));
                    if (env != PROD) {
                        put(ENV_KEY, env.name());
                    }
                }});
            });
        }

        public void createProfile(ProfileName name, AstraToken token, AstraEnvironment env, Optional<String> localEndpoint) {
            if (env.name().equalsIgnoreCase(LOCAL_NAME) && localEndpoint.isEmpty()) {
                throw new AstraCliException(FILE_ISSUE, "LOCAL environment requires @'!" + LOCAL_ENDPOINT_KEY + "!@ to be set");
            }

            iniTransforms.add(ini -> ini.addSection(name.unwrap(), new TreeMap<>() {{
                put(TOKEN_KEY, token.unsafeUnwrap());
                if (env != PROD) {
                    put(ENV_KEY, env.name());
                }
                if (env.name().equalsIgnoreCase(LOCAL_NAME) && localEndpoint.isPresent()) {
                    put(LOCAL_ENDPOINT_KEY, localEndpoint.get());
                }
            }}));
        }

        /**
         * Updates the access token, refresh token, and expiry for all profiles sharing {@code oldRefreshToken}.
         */
        public void rotateWebTokens(RefreshToken oldRefreshToken, SessionToken newAccessToken, RefreshToken newRefreshToken, Instant newExpiresAt) {
            iniTransforms.add(ini -> {
                val nodes = ini.nodes();

                for (int i = 0; i < nodes.size(); i++) {
                    if (!(nodes.get(i) instanceof IniSection section)) {
                        continue;
                    }

                    val stored = section.lookupKey(REFRESH_TOKEN_KEY).orElse(null);

                    if (stored == null || !MessageDigest.isEqual(stored.getBytes(StandardCharsets.UTF_8), oldRefreshToken.unsafeUnwrap().getBytes(StandardCharsets.UTF_8))) {
                        continue;
                    }

                    val pairs = new ArrayList<>(section.pairs().stream()
                        .filter(p -> !p.key().equals(SESSION_TOKEN_KEY) && !p.key().equals(REFRESH_TOKEN_KEY) && !p.key().equals(TOKEN_EXPIRES_AT_KEY))
                        .toList());
                    pairs.add(new IniKVPair(List.of(), SESSION_TOKEN_KEY, newAccessToken.unsafeUnwrap()));
                    pairs.add(new IniKVPair(List.of(), REFRESH_TOKEN_KEY, newRefreshToken.unsafeUnwrap()));
                    pairs.add(new IniKVPair(List.of(), TOKEN_EXPIRES_AT_KEY, String.valueOf(newExpiresAt.getEpochSecond())));
                    nodes.set(i, new IniSection(section.name(), pairs));
                }
            });
        }

        /** Sets (or replaces) a single key in an existing profile's section, leaving its other keys alone. */
        public void setProfileKey(ProfileName profileName, String key, String value) {
            iniTransforms.add(ini -> {
                val nodes = ini.nodes();

                for (int i = 0; i < nodes.size(); i++) {
                    if (!(nodes.get(i) instanceof IniSection section) || !section.name().equals(profileName.unwrap())) {
                        continue;
                    }

                    val pairs = new ArrayList<>(section.pairs().stream()
                        .filter(p -> !p.key().equals(key))
                        .toList());
                    pairs.add(new IniKVPair(List.of(), key, value));
                    nodes.set(i, new IniSection(section.name(), pairs));
                }
            });
        }

        /** Records the grant of the login saved by {@link #createWebProfile}; call it after, so the section exists. */
        public void setLoginGrant(ProfileName profileName, LoginGrant grant) {
            grant.requestedScope().ifPresent(v -> setProfileKey(profileName, GRANT_REQUESTED_SCOPE_KEY, v));
            if (!grant.requestedResources().isEmpty()) {
                setProfileKey(profileName, GRANT_REQUESTED_RESOURCE_KEY, String.join(" ", grant.requestedResources()));
            }
            grant.scope().ifPresent(v -> setProfileKey(profileName, GRANT_SCOPE_KEY, v));
            if (!grant.aud().isEmpty()) {
                setProfileKey(profileName, GRANT_AUD_KEY, String.join(" ", grant.aud()));
            }
            setProfileKey(profileName, GRANT_AUTHORIZE_ENDPOINT_KEY, grant.authorizeEndpoint());
            setProfileKey(profileName, GRANT_TOKEN_ENDPOINT_KEY, grant.tokenEndpoint());
            grant.revokeEndpoint().ifPresent(v -> setProfileKey(profileName, GRANT_REVOKE_ENDPOINT_KEY, v));
        }

        public void setDefault(ProfileName src) {
            copyProfile(src, DEFAULT);
        }

        public void renameProfile(ProfileName oldName, ProfileName newName) {
            copyProfile(oldName, newName);
            deleteProfile(oldName);
        }

        public void copyProfile(ProfileName src, ProfileName target) {
            iniTransforms.add((ini) -> {
                val srcSection = ini.getSections().stream()
                    .filter(s -> s.name().equals(src.unwrap()))
                    .findFirst()
                    .orElseThrow(() -> new AstraConfigFileException("Source profile '" + src + "' not found", backingFile));

                ini.deleteSection(target.unwrap());
                ini.addSection(target.unwrap(), srcSection);
            });
            cacheOps.add(() -> copyCacheDir(src, target));
        }

        public void deleteProfile(ProfileName profileName) {
            iniTransforms.add(ini -> ini.deleteSection(profileName.unwrap()));

            cacheOps.add(() ->
                ProfileLinkedCompletionsCache.pathForProfile(ctx, mkSource(profileName)).ifPresent(path -> {
                    try {
                        PathUtils.delete(path);
                    } catch (IOException e) {
                        ctx.log().exception("Error deleting completion cache at " + path, e);
                    }
                })
            );
        }

        private void copyCacheDir(ProfileName src, ProfileName target) {
            val maybeSrcPath = ProfileLinkedCompletionsCache.pathForProfile(ctx, mkSource(src));

            maybeSrcPath.filter(Files::exists).ifPresent(srcPath -> {
                val targetPath = ProfileLinkedCompletionsCache.pathForProfile(ctx, mkSource(target)).orElseThrow();

                try {
                    if (Files.exists(targetPath)) {
                        PathUtils.delete(targetPath);
                    }
                    PathUtils.copyDirectory(srcPath, targetPath);
                } catch (IOException e) {
                    ctx.log().exception("Error copying completion cache from " + src + " to " + target, e);
                }
            });
        }

        private ProfileSource mkSource(ProfileName profileName) {
            return usingDefaultFile()
                ? new ProfileSource.DefaultFile(profileName)
                : new ProfileSource.CustomFile(backingFile, profileName);
        }
    }

    private boolean usingDefaultFile() {
        try {
            return backingFile.toRealPath().equals(resolveDefaultAstraConfigFile(ctx).toRealPath());
        } catch (IOException e) {
            ctx.log().exception("Error resolving real file paths for checking if config file is default", e);
            return false;
        }
    }
}
