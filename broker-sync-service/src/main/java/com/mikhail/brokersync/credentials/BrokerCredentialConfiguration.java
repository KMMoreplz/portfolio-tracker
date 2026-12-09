package com.mikhail.brokersync.credentials;

import com.mikhail.brokersync.ImportAcquisition;
import com.mikhail.brokersync.tinvest.TInvestOperationsConfig;
import com.mikhail.common.broker.BrokerPeer;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.DependsOn;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "app.broker-connections.enabled", havingValue = "true")
class BrokerCredentialConfiguration {
    @Bean(destroyMethod = "close")
    BrokerPeer brokerKeyPeer(Environment env) {
        try {
            var dir = Path.of(env.getRequiredProperty("E52_BROKER_TLS_DIR"));
            return new BrokerPeer(URI.create(env.getRequiredProperty("E52_KEYS_PEER")),
                    BrokerPeer.tls(dir.resolve("broker.p12"), dir.resolve("pass"), dir.resolve("keys.cer")));
        } catch (Exception failed) { throw new IllegalStateException("Broker key-service TLS configuration is unavailable"); }
    }

    @Bean(destroyMethod = "close")
    @DependsOn("flywayInitializer")
    BrokerCredentialRuntime credentialRuntime(JdbcClient jdbc, BrokerPeer keys, Environment env, ImportAcquisition imports) {
        try {
            var dirs = Path.of(env.getRequiredProperty("E52_BROKER_TLS_DIR"));
            var endpoints = new String[]{env.getRequiredProperty("E52_PORTFOLIO_PEER"), env.getRequiredProperty("E52_BROKER_BIND"),
                    env.getRequiredProperty("E52_DEPOSIT_BIND")};
            var wrapper = BrokerKeyService.client(keys);
            // No local KEK fallback and no test base override in an application configured with this bean.
            for (var contour : BrokerCredentialVault.Environment.values()) wrapper.activeVersion(contour);
            return BrokerCredentialRuntime.start(jdbc, dirs, endpoints, env.getRequiredProperty("E52_BROWSER_ORIGIN"), wrapper,
                    contour -> TInvestOperationsConfig.forEnvironment(contour, Duration.ofSeconds(3), Duration.ofSeconds(8)), imports);
        } catch (Exception failed) { throw new IllegalStateException("Broker credential routes could not start with the supplied workload configuration"); }
    }
}
