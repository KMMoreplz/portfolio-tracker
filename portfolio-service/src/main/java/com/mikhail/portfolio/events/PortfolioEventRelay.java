package com.mikhail.portfolio.events;

import com.mikhail.events.KafkaConnection;
import com.mikhail.events.KafkaInboxPoller;
import com.mikhail.common.events.BrokerImportV1;
import java.util.List;
import com.mikhail.events.Outbox;
import com.mikhail.events.PollingRelay;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.support.TransactionTemplate;

@Configuration(proxyBeanMethods=false)
@EnableScheduling
@ConditionalOnProperty(name="app.events.enabled",havingValue="true")
class PortfolioEventRelay {
    @Bean KafkaConnection portfolioKafkaConnection(Environment env,
            @Value("${app.events.bootstrap}") String bootstrap,
            @Value("${app.events.protocol:PLAINTEXT}") String protocol,
            @Value("${app.events.mechanism:}") String mechanism,
            @Value("${app.events.jaas:}") String jaas) {
        return new KafkaConnection(bootstrap,protocol,mechanism,jaas,env.acceptsProfiles(Profiles.of("prod")));
    }

    @Bean(destroyMethod="close") KafkaConnection.Sender kafkaSender(KafkaConnection connection) { return connection.producer(); }

    @Bean(destroyMethod="close") KafkaInboxPoller brokerImportReader(KafkaConnection connection,KafkaConnection.Sender sender,BrokerImportInbox inbox) {
        return new KafkaInboxPoller(connection,"portfolio-import-v1",List.of(BrokerImportV1.PAGE,BrokerImportV1.TERMINAL,BrokerImportV1.CONFLICT),sender,inbox::record);
    }

    @Bean ConsumerTick brokerImportTick(KafkaInboxPoller reader) { return new ConsumerTick(reader); }
    record ConsumerTick(KafkaInboxPoller reader) {
        @Scheduled(fixedDelayString="${app.events.consumer-interval:PT1S}") public void tick() { reader.tick(); }
    }

    @Bean RelayTick portfolioRelayTick(JdbcClient jdbc, TransactionTemplate tx, KafkaConnection.Sender sender) {
        return new RelayTick(new PollingRelay(new Outbox(jdbc,"portfolio_outbox"),tx,sender,8));
    }

    record RelayTick(PollingRelay relay) {
        @Scheduled(fixedDelayString="${app.events.diagnostics-interval:PT1M}")
        public void report() {
            var backlog=relay.backlog();
            if (backlog.parked()>0 || backlog.oldestPendingSeconds()>60) {
                org.slf4j.LoggerFactory.getLogger(PortfolioEventRelay.class).warn("Outbox lag: pending={}, parked={}, ageSeconds={}",
                        backlog.pending(),backlog.parked(),backlog.oldestPendingSeconds());
            }
        }
        @Scheduled(fixedDelayString="${app.events.relay-interval:PT1S}")
        public void poll() {
            for (int i=0;i<8 && relay.once();i++) { /* bounded batch */ }
        }
    }
}
