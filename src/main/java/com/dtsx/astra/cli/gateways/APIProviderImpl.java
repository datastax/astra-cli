package com.dtsx.astra.cli.gateways;

import com.datastax.astra.client.DataAPIClient;
import com.datastax.astra.client.DataAPIDestination;
import com.datastax.astra.client.admin.DatabaseAdmin;
import com.datastax.astra.client.core.options.DataAPIClientOptions;
import com.datastax.astra.client.databases.Database;
import com.datastax.astra.client.databases.DatabaseOptions;
import com.dtsx.astra.cli.core.CliContext;
import com.dtsx.astra.cli.core.config.TokenSource;
import com.dtsx.astra.cli.core.exceptions.AstraCliException;
import com.dtsx.astra.cli.core.exceptions.internal.db.DbNotFoundException;
import com.dtsx.astra.cli.core.exceptions.internal.pcu.PcuGroupNotFoundException;
import com.dtsx.astra.cli.core.models.*;
import com.dtsx.astra.cli.core.output.Hint;
import com.dtsx.astra.cli.gateways.db.DbCache;
import com.dtsx.astra.cli.gateways.pcu.PcuCache;
import com.dtsx.astra.sdk.AstraOpsClient;
import com.dtsx.astra.sdk.db.DbOpsClient;
import com.dtsx.astra.sdk.db.domain.DatabaseInfo;
import com.dtsx.astra.sdk.pcu.PCUGroupOpsClient;
import com.dtsx.astra.sdk.pcu.PCUGroupsOpsClient;
import com.dtsx.astra.sdk.pcu.domain.PCUGroup;
import com.dtsx.astra.sdk.utils.ApiLocator;
import com.dtsx.astra.sdk.utils.AstraEnvironment;
import lombok.RequiredArgsConstructor;
import lombok.val;
import org.jetbrains.annotations.NotNull;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static com.dtsx.astra.cli.core.output.ExitCode.ILLEGAL_OPERATION;
import static com.dtsx.astra.cli.core.output.ExitCode.UNIQUENESS_ISSUE;

@RequiredArgsConstructor
public class APIProviderImpl implements APIProvider {
    private final CliContext ctx;
    private final TokenSource tokenSource;
    private final AstraEnvironment env;
    private final DbCache dbCache;
    private final PcuCache pcuCache;

    @Override
    public TokenSource tokenSource() {
        return tokenSource;
    }

    @Override
    public AstraOpsClient astraOpsClient() {
        return new AstraOpsClient(tokenSource.get().unsafeUnwrap(), env);
    }

    @Override
    public PCUGroupsOpsClient pcuGroupsClient() {
        return new PCUGroupsOpsClient(tokenSource.get().unsafeUnwrap(), env);
    }

    @Override
    public DbOpsClient dbOpsClient(DbRef dbRef) {
        return astraOpsClient().db().database(resolveDbId(dbRef).toString());
    }

    @Override
    public PCUGroupOpsClient pcuGroupOpsClient(PcuRef pcuRef) {
        return pcuGroupsClient().group(resolvePcuId(pcuRef));
    }

    @Override
    public Database dataApiDatabase(KeyspaceRef ksRef) {
        return dataApiClient().getDatabase(resolveDbId(ksRef.db()), resolveDbRegion(ksRef.db()), new DatabaseOptions().keyspace(ksRef.name()).token(tokenSource.get().unsafeUnwrap()));
    }

    @Override
    public DatabaseAdmin dataApiDatabaseAdmin(DbRef dbRef) {
        return dataApiClient().getAdmin().getDatabaseAdmin(resolveDbId(dbRef));
    }

    @Override
    public String apiEndpoint(DbRef dbRef, AstraEnvironment env) {
        return ApiLocator.getApiEndpoint(env, resolveDbId(dbRef).toString(), resolveDbRegion(dbRef));
    }

    private DataAPIClient dataApiClient() {
        val destination =
            (env == AstraEnvironment.PROD)
                ? DataAPIDestination.ASTRA :
            (env == AstraEnvironment.DEV)
                ? DataAPIDestination.ASTRA_DEV :
            (env == AstraEnvironment.TEST)
                ? DataAPIDestination.ASTRA_TEST
                : throwCantUseLocalWithDataApi();

        return new DataAPIClient(tokenSource.get().unsafeUnwrap(), new DataAPIClientOptions().destination(destination));
    }

    private DataAPIDestination throwCantUseLocalWithDataApi() {
        throw new AstraCliException(ILLEGAL_OPERATION, "@|bold,red Local environments are not supported for Data API operations. Please use a prod, dev, or test Astra environment.|@");
    }

    private UUID resolveDbId(DbRef ref) {
        val cachedId = dbCache.lookupDbId(ref);

        return cachedId.orElseGet(() -> ctx.log().loading("Resolving ID for database " + ctx.highlight(ref), (_) ->
            tryResolveDb(ref)
                .map(com.dtsx.astra.sdk.db.domain.Database::getId)
                .map(UUID::fromString)
                .orElseThrow(() -> new DbNotFoundException(ref))
        ));
    }

    private String resolveDbRegion(DbRef ref) {
        val cachedRegion = dbCache.lookupDbRegion(ref);

        return cachedRegion
            .map(RegionRef::unwrap)
            .orElseGet(() -> ctx.log().loading("Resolving region for database " + ctx.highlight(ref), (_) ->
                tryResolveDb(ref)
                    .map(com.dtsx.astra.sdk.db.domain.Database::getInfo)
                    .map(DatabaseInfo::getRegion)
                    .orElseThrow(() -> new DbNotFoundException(ref))
            ));
    }

    private UUID resolvePcuId(PcuRef ref) {
        val cachedId = pcuCache.lookupPcuGroupId(ref);

        return cachedId.orElseGet(() -> ctx.log().loading("Resolving ID for PCU group " + ctx.highlight(ref), (_) ->
            tryResolvePcuGroup(ref)
                .map(PCUGroup::getId)
                .orElseThrow(() -> new PcuGroupNotFoundException(ref))
        ));
    }

    @Override
    public Optional<com.dtsx.astra.sdk.db.domain.Database> tryResolveDb(@NotNull DbRef ref) {
        val cachedRef = dbCache.convertDbNameToIdIfCached(ref);

        val dbOpsClient = astraOpsClient().db();

        val dbInfo = cachedRef.<Optional<com.dtsx.astra.sdk.db.domain.Database>>fold(
            (id) -> dbOpsClient.findById(id.toString()),
            (name) -> {
                val all = dbOpsClient.findByName(name).toList();

                if (all.size() > 1) {
                    throw new AstraCliException(UNIQUENESS_ISSUE, """
                      @|bold,red Multiple databases with same name '%s' were found.|@
                    
                      Please use the target database's ID to resolve the conflict. Use @'!${cli.name} db list!@ to see each database's ID.
                    
                      Alternatively, if the command supports it, you can interactively select the target database by not passing a database identifier at all.
                    """.formatted(name), List.of(
                        new Hint("Example of using a database ID", "${cli.name} db get " + all.getFirst().getId()),
                        new Hint("Example of using interactive selection", "${cli.name} db get"),
                        new Hint("See all databases with their IDs", "${cli.name} db list")
                    ));
                }

                return (all.size() == 1) ? Optional.of(all.getFirst()) : Optional.empty();
            }
        );

        dbInfo.ifPresent(dbCache::cache);
        return dbInfo;
    }

    @Override
    public Optional<PCUGroup> tryResolvePcuGroup(@NotNull PcuRef ref) {
        val cachedRef = pcuCache.convertPcuTitleToIdIfCached(ref);

        val pcuGroupClient = pcuGroupsClient();

        val pcuGroup = cachedRef.<Optional<PCUGroup>>fold(
            pcuGroupClient::findById,
            (name) -> {
                val all = pcuGroupClient.findByTitle(name).toList();

                if (all.size() > 1) {
                    throw new AstraCliException(UNIQUENESS_ISSUE, """
                      @|bold,red Multiple PCU groups with same name '%s' were found.|@
                    
                      Please use the target PCU group's ID to resolve the conflict. Use @'!${cli.name} pcu list!@ to see each PCU group's ID.
                    
                      Alternatively, if the command supports it, you can interactively select the target PCU group by not passing a PCU group identifier at all.
                    """.formatted(name), List.of(
                        new Hint("Example of using a PCU group ID", "${cli.name} pcu get " + all.getFirst().getId()),
                        new Hint("Example of using interactive selection", "${cli.name} pcu get"),
                        new Hint("See all PCU groups with their IDs", "${cli.name} pcu list")
                    ));
                }

                return (all.size() == 1) ? Optional.of(all.getFirst()) : Optional.empty();
            }
        );

        pcuGroup.ifPresent((pg) -> {
            pcuCache.cachePcuGroupId(pg.getTitle(), pg.getId());
        });

        return pcuGroup;
    }
}
