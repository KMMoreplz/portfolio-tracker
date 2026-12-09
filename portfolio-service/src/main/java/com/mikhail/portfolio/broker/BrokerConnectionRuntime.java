package com.mikhail.portfolio.broker;

import com.mikhail.common.broker.BrokerPeer;
import com.mikhail.portfolio.events.BrokerImportInbox;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;

public record BrokerConnectionRuntime(BrokerConnections connections, BrokerPeer peer, BrokerPeer.Listener listener, BrokerAuthority authority) implements AutoCloseable {

    public static BrokerConnectionRuntime start(JdbcClient jdbc, TransactionTemplate portfolioTx, DriverManagerDataSource authorityDataSource,
                                                 Path credentials, String[] endpoints) throws Exception {
        return start(jdbc,portfolioTx,authorityDataSource,credentials,endpoints,null);
    }

    public static BrokerConnectionRuntime start(JdbcClient jdbc, TransactionTemplate portfolioTx, DriverManagerDataSource authorityDataSource,
                                                 Path credentials, String[] endpoints, BrokerImportInbox imports) throws Exception {
        var authorityJdbc = JdbcClient.create(authorityDataSource);
        authorityJdbc.sql("SELECT account_id,probe_ref FROM broker_authority.connection WHERE false").query().listOfRows();
        if (imports!=null) authorityJdbc.sql("SELECT run_id FROM broker_authority.import_grant WHERE false").query().listOfRows();
        var clock = Clock.systemUTC();
        var authority = new BrokerAuthority(authorityJdbc, new TransactionTemplate(new JdbcTransactionManager(authorityDataSource)), clock);
        var permits = new BrokerDepositPermit(jdbc, clock, Duration.ofMinutes(2), (session, scope) ->
                BrokerSessions.active(session, scope.ownerId()) && authority.pending(session, scope));
        var trust = credentials.resolve("broker.cer");
        var tls = BrokerPeer.tls(credentials.resolve("portfolio.p12"), credentials.resolve("pass"), trust);
        var peer = new BrokerPeer(URI.create(endpoints[1]), tls);
        try {
            var connections = new BrokerConnections(authority, permits, new BrokerAccountBinding(jdbc, portfolioTx), peer,
                    URI.create(endpoints[2]), authority::continuity,imports);
            var listener = BrokerPeer.listen(bind(endpoints[0]), tls, trust, connections::incoming);
            return new BrokerConnectionRuntime(connections, peer, listener,authority);
        } catch (Exception failure) { peer.close(); throw failure; }
    }

    private static InetSocketAddress bind(String origin) {
        var uri = URI.create(origin);
        if (!"https".equals(uri.getScheme()) || uri.getPort() < 1 || uri.getHost() == null) throw new IllegalArgumentException("Invalid workload bind");
        return new InetSocketAddress(uri.getHost(), uri.getPort());
    }
    @Override public void close() { try { listener.close(); } finally { peer.close(); } }
}
