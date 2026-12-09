package com.mikhail.brokersync;

import com.mikhail.brokersync.credentials.BrokerCredentialRuntime;
import org.springframework.beans.factory.ObjectProvider;
import com.mikhail.common.events.BrokerImportV1;
import com.mikhail.events.KafkaConnection;
import com.mikhail.events.KafkaInboxPoller;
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

import java.util.List;

@Configuration(proxyBeanMethods=false)
@EnableScheduling
@ConditionalOnProperty(name="app.events.enabled",havingValue="true")
public class ImportKafka {
    @Bean KafkaConnection brokerConnection(Environment env,@Value("${app.events.bootstrap}") String bootstrap,
            @Value("${app.events.protocol:PLAINTEXT}") String protocol,@Value("${app.events.mechanism:}") String mechanism,
            @Value("${app.events.jaas:}") String jaas) {
        return new KafkaConnection(bootstrap,protocol,mechanism,jaas,env.acceptsProfiles(Profiles.of("prod")));
    }
    @Bean(destroyMethod="close") KafkaConnection.Sender brokerSender(KafkaConnection connection) { return connection.producer(); }
    @Bean(destroyMethod="close") KafkaInboxPoller brokerAckReader(KafkaConnection connection,KafkaConnection.Sender sender,ImportAckInbox inbox) {
        return new KafkaInboxPoller(connection,"broker-sync-ack-v1",List.of(BrokerImportV1.ACK),sender,inbox::record);
    }
    @Bean Tick brokerKafkaTick(JdbcClient jdbc,TransactionTemplate tx,KafkaConnection.Sender sender,KafkaInboxPoller reader,
                              ImportAcquisition imports,ObjectProvider<BrokerCredentialRuntime> credentials) {
        return new Tick(relay(jdbc,tx,sender,imports,credentials::getIfAvailable),reader);
    }
    public static PollingRelay relay(JdbcClient jdbc,TransactionTemplate tx,PollingRelay.Sender sender,ImportAcquisition imports,
                             java.util.function.Supplier<BrokerCredentialRuntime> credentials) {
        return new PollingRelay(Outbox.suppressible(jdbc,"broker_sync.outbox"),tx,sender,8,event -> {
            var runtime=credentials.get();
            return imports.publication(event,runtime==null ? null : runtime.vault()::requireImport);
        });
    }
    record Tick(PollingRelay relay,KafkaInboxPoller reader) {
        @Scheduled(fixedDelayString="${app.events.diagnostics-interval:PT1M}")
        public void report() {
            var backlog=relay.backlog();
            if (backlog.parked()>0 || backlog.oldestPendingSeconds()>60) {
                org.slf4j.LoggerFactory.getLogger(ImportKafka.class).warn("Import outbox lag: pending={}, parked={}, ageSeconds={}",
                        backlog.pending(),backlog.parked(),backlog.oldestPendingSeconds());
            }
        }
        @Scheduled(fixedDelayString="${app.events.consumer-interval:PT1S}") public void poll() {
            reader.tick();
            for(int i=0;i<8 && relay.once();i++) { /* bounded batch */ }
        }
    }
}
