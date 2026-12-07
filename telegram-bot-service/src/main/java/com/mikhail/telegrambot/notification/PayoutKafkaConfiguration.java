package com.mikhail.telegrambot.notification;

import com.mikhail.common.events.PayoutCandidateV1;
import com.mikhail.events.KafkaConnection;
import com.mikhail.events.KafkaInboxPoller;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.scheduling.annotation.Scheduled;

import java.util.List;

@Configuration(proxyBeanMethods=false)
@ConditionalOnProperty(name="app.events.enabled",havingValue="true")
class PayoutKafkaConfiguration {
    @Bean KafkaConnection botKafkaConnection(Environment env,@Value("${app.events.bootstrap}") String bootstrap,
            @Value("${app.events.protocol:PLAINTEXT}") String protocol,@Value("${app.events.mechanism:}") String mechanism,
            @Value("${app.events.jaas:}") String jaas) {
        return new KafkaConnection(bootstrap,protocol,mechanism,jaas,env.acceptsProfiles(Profiles.of("prod")));
    }
    @Bean(destroyMethod="close") KafkaConnection.Sender botKafkaSender(KafkaConnection connection) { return connection.producer(); }
    @Bean(destroyMethod="close") KafkaInboxPoller payoutKafkaReader(KafkaConnection connection,KafkaConnection.Sender sender,PayoutCandidateInbox inbox) {
        return new KafkaInboxPoller(connection,"telegram-payout-v1",List.of(PayoutCandidateV1.TOPIC),sender,inbox::kafka);
    }
    @Bean Tick payoutTick(KafkaInboxPoller reader) { return new Tick(reader); }
    record Tick(KafkaInboxPoller reader) {
        @Scheduled(fixedDelayString="${app.events.consumer-interval:PT1S}") public void poll() { reader.tick(); }
    }
}
