package com.mikhail.marketdata.tracking;

import com.mikhail.common.events.TrackedInstrumentsChangedV1;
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
class TrackingKafkaConfiguration {
    @Bean KafkaConnection marketKafkaConnection(Environment env,
            @Value("${app.events.bootstrap}") String bootstrap,@Value("${app.events.protocol:PLAINTEXT}") String protocol,
            @Value("${app.events.mechanism:}") String mechanism,@Value("${app.events.jaas:}") String jaas) {
        return new KafkaConnection(bootstrap,protocol,mechanism,jaas,env.acceptsProfiles(Profiles.of("prod")));
    }
    @Bean(destroyMethod="close") KafkaConnection.Sender marketKafkaSender(KafkaConnection connection) { return connection.producer(); }
    @Bean(destroyMethod="close") KafkaInboxPoller trackingKafkaReader(KafkaConnection connection,KafkaConnection.Sender sender,
                                                                        TrackingKafkaInbox inbox,PortfolioTrackingShadowPoller snapshot) {
        return new KafkaInboxPoller(connection,"market-tracking-v1",List.of(TrackedInstrumentsChangedV1.TOPIC),sender,inbox::record);
    }
    @Bean TrackingDeliveryTick trackingDeliveryTick(KafkaInboxPoller reader,PortfolioTrackingShadowPoller snapshot) {
        return new TrackingDeliveryTick(reader,snapshot);
    }
    record TrackingDeliveryTick(KafkaInboxPoller reader,PortfolioTrackingShadowPoller snapshot) {
        @Scheduled(fixedDelayString="${app.events.consumer-interval:PT1S}") public void tick() {
            reader.tick();
            snapshot.reconcileIfBehind();
        }
    }
}
