package com.mikhail.brokersync.credentials;

import com.mikhail.brokersync.ImportAcquisition;
import com.mikhail.brokersync.tinvest.TInvestOperationsClient;
import com.mikhail.brokersync.tinvest.TInvestOperationsConfig;
import com.mikhail.common.broker.BrokerPeer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import org.springframework.jdbc.core.simple.JdbcClient;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Path;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Function;

public record BrokerCredentialRuntime(BrokerPeer peer, BrokerPeer.Listener listener, HttpsServer deposit,
                                      ExecutorService depositWorkers, BrokerCredentialVault vault) implements AutoCloseable {
    public static BrokerCredentialRuntime start(JdbcClient jdbc, Path credentials, String[] endpoints, String origin,
            BrokerCredentialVault.WrappingKeys keys, Function<TInvestOperationsConfig.Environment, TInvestOperationsConfig> source) throws Exception {
        return start(jdbc,credentials,endpoints,origin,keys,source,null);
    }

    public static BrokerCredentialRuntime start(JdbcClient jdbc, Path credentials, String[] endpoints, String origin,
            BrokerCredentialVault.WrappingKeys keys, Function<TInvestOperationsConfig.Environment, TInvestOperationsConfig> source,
            ImportAcquisition imports) throws Exception {
        var trust = credentials.resolve("portfolio.cer");
        var pass = credentials.resolve("pass");
        var mutualTls = BrokerPeer.tls(credentials.resolve("broker.p12"), pass, trust);
        var depositTls = BrokerPeer.tls(credentials.resolve("deposit.p12"), pass, trust);
        var peer = new BrokerPeer(URI.create(endpoints[0]), mutualTls);
        BrokerPeer.Listener listener = null;
        HttpsServer deposit = null;
        var workers = Executors.newFixedThreadPool(8);
        try {
            var vault = new BrokerCredentialVault(jdbc, BrokerWorkload.authority(peer), keys);
            var workload = new BrokerWorkload(peer, vault, e -> new TInvestOperationsClient(source.apply(e)), imports);
            listener = BrokerPeer.listen(bind(endpoints[1]), mutualTls, trust, workload::incoming);
            deposit = HttpsServer.create(bind(endpoints[2]), 32);
            deposit.setHttpsConfigurator(new HttpsConfigurator(depositTls));
            deposit.setExecutor(workers);
            deposit.createContext("/credential-deposit", TlsCredentialDeposit.forVault(URI.create(origin), workload::reserve, vault));
            deposit.start();
            return new BrokerCredentialRuntime(peer, listener, deposit, workers, vault);
        } catch (Exception failure) {
            if (deposit != null) deposit.stop(0);
            workers.shutdownNow();
            if (listener != null) listener.close();
            peer.close();
            throw failure;
        }
    }
    private static InetSocketAddress bind(String origin) {
        var uri = URI.create(origin);
        if (!"https".equals(uri.getScheme()) || uri.getPort() < 1 || uri.getHost() == null) throw new IllegalArgumentException("Invalid broker bind");
        return new InetSocketAddress(uri.getHost(), uri.getPort());
    }
    @Override public void close() { try { deposit.stop(0); depositWorkers.shutdownNow(); listener.close(); } finally { peer.close(); } }
}
