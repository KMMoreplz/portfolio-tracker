package com.mikhail.events;

import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public final class KafkaConnection {
    private final Map<String,Object> settings;

    public KafkaConnection(String bootstrap, String protocol, String mechanism, String jaas, boolean production) {
        if (bootstrap.isBlank()) throw new IllegalArgumentException("Kafka bootstrap servers are required");
        if (!Set.of("PLAINTEXT", "SSL", "SASL_SSL").contains(protocol)
                || (production && !"SASL_SSL".equals(protocol))) {
            throw new IllegalArgumentException("Kafka production requires authenticated TLS (SASL_SSL)");
        }
        var props = new HashMap<String,Object>();
        props.put("bootstrap.servers",bootstrap); props.put("security.protocol",protocol);
        if (protocol.equals("SASL_SSL")) {
            if (mechanism.isBlank() || jaas.isBlank()) throw new IllegalArgumentException("Kafka workload credentials required");
            props.put("sasl.mechanism",mechanism); props.put("sasl.jaas.config",jaas);
        }
        this.settings=Map.copyOf(props);
    }

    public Sender producer() {
        var props=new HashMap<>(settings);
        props.put("acks","all"); props.put("enable.idempotence",true);
        props.put("max.block.ms",3000); props.put("request.timeout.ms",3000); props.put("delivery.timeout.ms",6000);
        return new Sender(new KafkaProducer<>(props,new StringSerializer(),new StringSerializer()));
    }

    public KafkaConsumer<String,String> consumer(String group) {
        var props=new HashMap<>(settings);
        props.put("group.id",group); props.put("enable.auto.commit",false); props.put("auto.offset.reset","earliest");
        props.put("allow.auto.create.topics",false); props.put("max.poll.records",8); props.put("isolation.level","read_committed");
        return new KafkaConsumer<>(props,new StringDeserializer(),new StringDeserializer());
    }

    public static final class Sender implements PollingRelay.Sender, AutoCloseable {
        private final KafkaProducer<String,String> producer;
        private Sender(KafkaProducer<String,String> producer) { this.producer=producer; }
        @Override public void send(Outbox.Event event) throws PollingRelay.SendFailed {
            var record=new ProducerRecord<>(event.topic(),event.key(),event.payload());
            record.headers().add("event-id",event.id().toString().getBytes(StandardCharsets.US_ASCII));
            try {
                producer.send(record).get(7,TimeUnit.SECONDS);
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Kafka delivery interrupted",stopped);
            } catch (ExecutionException | TimeoutException | org.apache.kafka.common.KafkaException failed) {
                throw new PollingRelay.SendFailed(failed);
            }
        }
        @Override public void close() { producer.close(Duration.ofSeconds(2)); }
    }
}
