package com.mikhail.portfolio.broker;

import com.mikhail.portfolio.events.BrokerImportInbox;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.DependsOn;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import java.nio.file.Files;
import java.nio.file.Path;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "app.broker-connections.enabled", havingValue = "true")
class BrokerConnectionConfiguration {
    @Bean(destroyMethod = "close")
    @DependsOn("flywayInitializer")
    BrokerConnectionRuntime brokerConnectionRuntime(JdbcClient jdbc, TransactionTemplate tx, Environment env, BrokerImportInbox imports) {
        try {
            var url = env.getRequiredProperty("E52_AUTHORITY_DB_URL");
            if (url.equals(env.getRequiredProperty("spring.datasource.url"))) throw new IllegalStateException("Expected a separate authorization database");
            var password = Files.readString(path(env, "E52_AUTHORITY_PASSWORD_FILE")).stripTrailing();
            var ds = new DriverManagerDataSource(url, env.getRequiredProperty("E52_AUTHORITY_DB_USER"), password);
            var endpoints = new String[]{env.getRequiredProperty("E52_PORTFOLIO_BIND"), env.getRequiredProperty("E52_BROKER_PEER"),
                    env.getRequiredProperty("E52_DEPOSIT_PUBLIC_URL")};
            return BrokerConnectionRuntime.start(jdbc, tx, ds, path(env, "E52_PORTFOLIO_TLS_DIR"), endpoints, imports);
        } catch (Exception failed) { throw new IllegalStateException("Broker connections could not start with the supplied authority and TLS configuration"); }
    }

    @Bean BrokerConnections brokerConnections(BrokerConnectionRuntime runtime) { return runtime.connections(); }
    private static Path path(Environment env, String key) { return Path.of(env.getRequiredProperty(key)); }
}
