package com.dtsx.astra.cli.gateways;

import com.dtsx.astra.cli.core.completions.CompletionsCache;
import com.dtsx.astra.cli.core.config.SessionTokenSource;
import com.dtsx.astra.cli.core.models.AuthToken;
import com.dtsx.astra.cli.gateways.db.DbGateway;
import com.dtsx.astra.cli.gateways.db.cdc.CdcGateway;
import com.dtsx.astra.cli.gateways.db.collection.CollectionGateway;
import com.dtsx.astra.cli.gateways.db.keyspace.KeyspaceGateway;
import com.dtsx.astra.cli.gateways.db.region.RegionGateway;
import com.dtsx.astra.cli.gateways.db.table.TableGateway;
import com.dtsx.astra.cli.gateways.downloads.DownloadsGateway;
import com.dtsx.astra.cli.gateways.org.OrgGateway;
import com.dtsx.astra.cli.gateways.pcu.PcuGateway;
import com.dtsx.astra.cli.gateways.pcu.associations.PcuAssociationsGateway;
import com.dtsx.astra.cli.gateways.role.RoleGateway;
import com.dtsx.astra.cli.gateways.streaming.StreamingGateway;
import com.dtsx.astra.cli.gateways.token.TokenGateway;
import com.dtsx.astra.cli.gateways.upgrade.UpgradeGateway;
import com.dtsx.astra.cli.gateways.user.UserGateway;
import com.dtsx.astra.cli.gateways.weblogin.WebLoginGateway;
import com.dtsx.astra.sdk.utils.AstraEnvironment;

public interface GatewayProvider {
    DbGateway mkDbGateway(AuthToken token, AstraEnvironment env, CompletionsCache dbCompletionsCache);

    PcuGateway mkPcuGateway(AuthToken token, AstraEnvironment env, CompletionsCache pcuCompletionsCache);

    PcuAssociationsGateway mkPcuAssociationsGateway(AuthToken token, AstraEnvironment env);

    OrgGateway mkOrgGateway();
    
    CollectionGateway mkCollectionGateway(AuthToken token, AstraEnvironment env);
    
    KeyspaceGateway mkKeyspaceGateway(AuthToken token, AstraEnvironment env);
    
    CdcGateway mkCdcGateway(AuthToken token, AstraEnvironment env);
    
    RegionGateway mkRegionGateway(AuthToken token, AstraEnvironment env);
    
    DownloadsGateway mkDownloadsGateway();
    
    StreamingGateway mkStreamingGateway(AuthToken token, AstraEnvironment env, CompletionsCache tenantCompletionsCache);
    
    RoleGateway mkRoleGateway(AuthToken token, AstraEnvironment env, CompletionsCache roleCompletionsCache);
    
    TableGateway mkTableGateway(AuthToken token, AstraEnvironment env);
    
    TokenGateway mkTokenGateway(AuthToken token, AstraEnvironment env);

    UserGateway mkUserGateway(AuthToken token, AstraEnvironment env, CompletionsCache userCompletionsCache);

    UpgradeGateway mkUpgradeGateway();

    /**
     * Makes the gateways of this command renew a browser login while the command runs, instead of sending the token it started with.
     * Applies to gateways made with the token {@code login} was created for; any other token stays fixed.
     */
    default void useSessionLogin(SessionTokenSource login) {}

    WebLoginGateway mkWebLoginGateway();
}
