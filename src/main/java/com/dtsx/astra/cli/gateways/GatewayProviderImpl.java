package com.dtsx.astra.cli.gateways;

import com.dtsx.astra.cli.core.CliContext;
import com.dtsx.astra.cli.core.completions.CompletionsCache;
import com.dtsx.astra.cli.core.completions.caches.RoleCompletionsCache;
import com.dtsx.astra.cli.core.config.SessionTokenSource;
import com.dtsx.astra.cli.core.config.TokenSource;
import com.dtsx.astra.cli.core.models.AuthToken;
import com.dtsx.astra.cli.gateways.db.DbGateway;
import com.dtsx.astra.cli.gateways.db.DbGatewayCompletionsCacheWrapper;
import com.dtsx.astra.cli.gateways.db.DbGatewayImpl;
import com.dtsx.astra.cli.gateways.db.cdc.CdcGateway;
import com.dtsx.astra.cli.gateways.db.cdc.CdcGatewayImpl;
import com.dtsx.astra.cli.gateways.db.collection.CollectionGateway;
import com.dtsx.astra.cli.gateways.db.collection.CollectionGatewayImpl;
import com.dtsx.astra.cli.gateways.db.keyspace.KeyspaceGateway;
import com.dtsx.astra.cli.gateways.db.keyspace.KeyspaceGatewayImpl;
import com.dtsx.astra.cli.gateways.db.region.RegionGateway;
import com.dtsx.astra.cli.gateways.db.region.RegionGatewayImpl;
import com.dtsx.astra.cli.gateways.db.table.TableGateway;
import com.dtsx.astra.cli.gateways.db.table.TableGatewayImpl;
import com.dtsx.astra.cli.gateways.downloads.DownloadsGateway;
import com.dtsx.astra.cli.gateways.downloads.DownloadsGatewayImpl;
import com.dtsx.astra.cli.gateways.org.OrgGateway;
import com.dtsx.astra.cli.gateways.org.OrgGatewayImpl;
import com.dtsx.astra.cli.gateways.pcu.PcuGateway;
import com.dtsx.astra.cli.gateways.pcu.PcuGatewayCompletionsCacheWrapper;
import com.dtsx.astra.cli.gateways.pcu.PcuGatewayImpl;
import com.dtsx.astra.cli.gateways.pcu.associations.PcuAssociationsGateway;
import com.dtsx.astra.cli.gateways.pcu.associations.PcuAssociationsGatewayImpl;
import com.dtsx.astra.cli.gateways.role.RoleGateway;
import com.dtsx.astra.cli.gateways.role.RoleGatewayCompletionsCacheWrapper;
import com.dtsx.astra.cli.gateways.role.RoleGatewayImpl;
import com.dtsx.astra.cli.gateways.role.RoleGatewayPersistentCacheWrapper;
import com.dtsx.astra.cli.gateways.streaming.StreamingGateway;
import com.dtsx.astra.cli.gateways.streaming.StreamingGatewayCompletionsCacheWrapper;
import com.dtsx.astra.cli.gateways.streaming.StreamingGatewayImpl;
import com.dtsx.astra.cli.gateways.token.TokenGateway;
import com.dtsx.astra.cli.gateways.token.TokenGatewayImpl;
import com.dtsx.astra.cli.gateways.upgrade.UpgradeGateway;
import com.dtsx.astra.cli.gateways.upgrade.UpgradeGatewayImpl;
import com.dtsx.astra.cli.gateways.user.UserGateway;
import com.dtsx.astra.cli.gateways.user.UserGatewayCompletionsCacheWrapper;
import com.dtsx.astra.cli.gateways.user.UserGatewayImpl;
import com.dtsx.astra.cli.gateways.weblogin.WebLoginGateway;
import com.dtsx.astra.cli.gateways.weblogin.WebLoginGatewayImpl;
import com.dtsx.astra.sdk.utils.AstraEnvironment;
import lombok.RequiredArgsConstructor;
import lombok.val;

import java.util.function.Supplier;

@RequiredArgsConstructor
public class GatewayProviderImpl implements GatewayProvider {
    private final Supplier<CliContext> ctxSupplier;

    private volatile SessionTokenSource sessionLogin;

    @Override
    public DbGateway mkDbGateway(AuthToken token, AstraEnvironment env, CompletionsCache dbCompletionsCache) {
        return new DbGatewayCompletionsCacheWrapper(new DbGatewayImpl(ctx(), apiProvider(token, env), env, GlobalInfoCache.INSTANCE), dbCompletionsCache);
    }

    @Override
    public PcuGateway mkPcuGateway(AuthToken token, AstraEnvironment env, CompletionsCache pcuCompletionsCache) {
        return new PcuGatewayCompletionsCacheWrapper(new PcuGatewayImpl(ctx(), apiProvider(token, env)), pcuCompletionsCache);
    }

    @Override
    public PcuAssociationsGateway mkPcuAssociationsGateway(AuthToken token, AstraEnvironment env) {
        return new PcuAssociationsGatewayImpl(ctx(), apiProvider(token, env));
    }

    @Override
    public OrgGateway mkOrgGateway() {
        return new OrgGatewayImpl(ctx());
    }

    @Override
    public CollectionGateway mkCollectionGateway(AuthToken token, AstraEnvironment env) {
        return new CollectionGatewayImpl(ctx(), apiProvider(token, env));
    }

    @Override
    public KeyspaceGateway mkKeyspaceGateway(AuthToken token, AstraEnvironment env) {
        return new KeyspaceGatewayImpl(ctx(), apiProvider(token, env));
    }

    @Override
    public CdcGateway mkCdcGateway(AuthToken token, AstraEnvironment env) {
        return new CdcGatewayImpl(ctx(), apiProvider(token, env));
    }

    @Override
    public RegionGateway mkRegionGateway(AuthToken token, AstraEnvironment env) {
        return new RegionGatewayImpl(ctx(), apiProvider(token, env));
    }

    @Override
    public DownloadsGateway mkDownloadsGateway() {
        return new DownloadsGatewayImpl(ctx());
    }

    @Override
    public StreamingGateway mkStreamingGateway(AuthToken token, AstraEnvironment env, CompletionsCache tenantCompletionsCache) {
        return new StreamingGatewayCompletionsCacheWrapper(new StreamingGatewayImpl(ctx(), apiProvider(token, env)), tenantCompletionsCache);
    }

    @Override
    public RoleGateway mkRoleGateway(AuthToken token, AstraEnvironment env, CompletionsCache roleCompletionsCache) {
        return new RoleGatewayPersistentCacheWrapper(ctx(), new RoleGatewayCompletionsCacheWrapper(new RoleGatewayImpl(ctx(), apiProvider(token, env)), roleCompletionsCache), ctx().home().dirs.cache::use);
    }

    @Override
    public TableGateway mkTableGateway(AuthToken token, AstraEnvironment env) {
        return new TableGatewayImpl(ctx(), apiProvider(token, env));
    }

    @Override
    public TokenGateway mkTokenGateway(AuthToken token, AstraEnvironment env) {
        return new TokenGatewayImpl(ctx(), apiProvider(token, env), mkRoleGateway(token, env, new RoleCompletionsCache(ctx())), mkOrgGateway());
    }

    @Override
    public UserGateway mkUserGateway(AuthToken token, AstraEnvironment env, CompletionsCache userCompletionsCache) {
        return new UserGatewayCompletionsCacheWrapper(new UserGatewayImpl(ctx(), apiProvider(token, env), new RoleGatewayImpl(ctx(), apiProvider(token, env))), userCompletionsCache);
    }

    @Override
    public UpgradeGateway mkUpgradeGateway() {
        return new UpgradeGatewayImpl(ctx());
    }

    @Override
    public WebLoginGateway mkWebLoginGateway() {
        return new WebLoginGatewayImpl(ctx());
    }

    @Override
    public void useSessionLogin(SessionTokenSource login) {
        this.sessionLogin = login;
    }

    private APIProvider apiProvider(AuthToken token, AstraEnvironment env) {
        return APIProvider.mkDefault(ctx(), tokenSource(token), env);
    }

    // commands pass profile().token(), which is the token of the login when the command started, so that is how its gateways are told apart from a --token
    public TokenSource tokenSource(AuthToken token) {
        val login = sessionLogin;
        return (login != null && login.isFor(token)) ? login : TokenSource.constant(token);
    }

    private CliContext ctx() {
        return ctxSupplier.get();
    }
}
