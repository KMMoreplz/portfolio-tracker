package com.mikhail.portfolio;

import com.mikhail.common.events.TrackedInstrumentsChangedV1;
import com.mikhail.events.KafkaConnection;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@ActiveProfiles("test")
@Testcontainers
@DirtiesContext(classMode=DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT, properties={
        "app.events.enabled=true", "app.events.tracked-snapshot-interval=PT0.2S",
        "app.market-tracked.epoch=17c1ee97-25c8-41dd-915a-1715357dddf6",
        "app.market-tracked.read-key=pt-market-tracked-synthetic-only-fixture-key-20261204",
        "spring.flyway.locations=classpath:db/migration,classpath:db/roles"
})
class TrackedInstrumentsRecoveryTest {
    private static final String TOPIC=TrackedInstrumentsChangedV1.TOPIC;
    private static final Set<String> TOPICS=Set.of(TOPIC,"broker-operation-observed.v1","broker-import-progress.v1","broker-import-conflict.v1");
    @Container static final KafkaContainer KAFKA=new KafkaContainer("apache/kafka:4.1.2");
    @Container static final PostgreSQLContainer<?> PG=new PostgreSQLContainer<>("postgres:17-alpine")
            .withInitScript("tracked-snapshot-roles.sql");

    @DynamicPropertySource static void properties(DynamicPropertyRegistry r) throws Exception {
        r.add("spring.datasource.url",PG::getJdbcUrl);
        r.add("spring.datasource.username",PG::getUsername);
        r.add("spring.datasource.password",PG::getPassword);
        r.add("app.events.bootstrap",KAFKA::getBootstrapServers);
        try (var admin=Admin.create(Map.of("bootstrap.servers",KAFKA.getBootstrapServers()))) {
            admin.createTopics(TOPICS.stream().map(t -> new NewTopic(t,1,(short) 1)).toList()).all().get(15,TimeUnit.SECONDS);
        }
    }

    @Autowired JdbcClient jdbc;
    @Autowired ObjectMapper json;
    @LocalServerPort int port;


    @Test void committedMembershipReachesKafkaBeforeAnySnapshotGet() throws Exception {
        // Model the initial E3 bootstrap GET exactly once, then stop market polling.
        try (var http=HttpClient.newHttpClient()) {
            var request=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+"/internal/market/tracked-instruments"))
                    .timeout(Duration.ofSeconds(5)).header("X-Service-Key","pt-market-tracked-synthetic-only-fixture-key-20261204").GET().build();
            var initial=http.send(request,HttpResponse.BodyHandlers.ofString());
            assertEquals(200,initial.statusCode());
            long previous=json.readTree(initial.body()).path("throughSeq").longValue();
            jdbc.sql("""
                    WITH u AS (INSERT INTO users(email,password_hash) VALUES ('tracked-scheduler@example.invalid','fixture') RETURNING id),
                    p AS (INSERT INTO portfolio(owner_id,name,base_currency) SELECT id,'fixture','RUB' FROM u RETURNING id),
                    l AS (INSERT INTO position_market_listing(ticker,venue,source_name,external_id,issue_isin,trading_class,instrument_kind,currency,evidence_ref)
                         VALUES ('KAFKATRACK','MOEX','t-invest','fixture-uid','RU0009029540','TQBR','share','RUB','fixture:verified') RETURNING id)
                    INSERT INTO position(portfolio_id,ticker,quantity,average_price,currency,market_listing_id)
                    SELECT p.id,'KAFKATRACK',1,10,'RUB',l.id FROM p CROSS JOIN l
                    """).update();
            var connection=new KafkaConnection(KAFKA.getBootstrapServers(),"PLAINTEXT","","",false);
            TrackedInstrumentsChangedV1 actual=null;
            try (var consumer=connection.consumer("observe-scheduler-"+UUID.randomUUID())) {
                consumer.subscribe(List.of(TOPIC));
                long deadline=System.nanoTime()+Duration.ofSeconds(12).toNanos();
                while (actual==null && System.nanoTime()<deadline) {
                    for (var entry:consumer.poll(Duration.ofMillis(200))) {
                        var candidate=json.readValue(entry.value(),TrackedInstrumentsChangedV1.class);
                        if (candidate.throughSeq()>previous) actual=candidate;
                    }
                }
            }
            assertNotNull(actual,"portfolio must emit the new revision while the market makes no GET");
            assertEquals(previous+1,actual.throughSeq());
            assertEquals("live",actual.mode());
            var recovered=http.send(request,HttpResponse.BodyHandlers.ofString());
            assertEquals(200,recovered.statusCode());
            var page=json.readTree(recovered.body());
            assertEquals(actual.throughSeq(),page.path("throughSeq").longValue());
            assertEquals(actual.setDigest(),page.path("setDigest").asText());
            assertEquals(1,page.path("ids").size());
        }
    }
}
