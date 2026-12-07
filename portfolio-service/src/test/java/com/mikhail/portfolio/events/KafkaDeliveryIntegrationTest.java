package com.mikhail.portfolio.events;

import com.mikhail.events.KafkaConnection;
import com.mikhail.events.Outbox;
import com.mikhail.events.PollingRelay;
import com.mikhail.common.events.BrokerImportV1;
import com.mikhail.events.ImportDigests;
import com.mikhail.events.Inbox;
import com.mikhail.events.KafkaInboxPoller;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.admin.Admin;
import tools.jackson.databind.ObjectMapper;
import org.apache.kafka.common.TopicPartition;
import java.time.Duration;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import org.apache.kafka.clients.admin.NewTopic;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;
import org.flywaydb.core.Flyway;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@Testcontainers
class KafkaDeliveryIntegrationTest {
    private static final String TOPIC = "tracked-instruments-changed.v1";
    @Container static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:4.1.2");
    @Container static final PostgreSQLContainer<?> BROKER_DB = new PostgreSQLContainer<>("postgres:17-alpine");
    @Container static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:17-alpine")
            .withInitScript("tracked-snapshot-roles.sql");
    static JdbcClient jdbc;
    static TransactionTemplate tx;

    @BeforeAll static void setup() throws Exception {
        var ds = new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword());
        Flyway.configure().dataSource(ds).locations("classpath:db/migration", "classpath:db/roles").load().migrate();
        jdbc = JdbcClient.create(ds);
        tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        try (var admin = Admin.create(Map.of("bootstrap.servers", KAFKA.getBootstrapServers()))) {
            admin.createTopics(java.util.stream.Stream.of(TOPIC,"fixture-inbox.v1","fixture-inbox.v1.dlq", BrokerImportV1.PAGE, BrokerImportV1.TERMINAL, BrokerImportV1.CONFLICT, BrokerImportV1.ACK)
                    .map(topic -> new NewTopic(topic,1,(short) 1)).toList()).all().get(15, TimeUnit.SECONDS);
            jdbc.sql("CREATE TABLE fixture_inbox (event_id UUID PRIMARY KEY, content_digest TEXT NOT NULL)").update();
            jdbc.sql("CREATE TABLE fixture_effect (event_id UUID PRIMARY KEY)").update();
        }
    }

    @Test void crashAfterKafkaAckRepeatsTheSameEnvelopeAndDoesNotAdvanceTheKey() throws Exception {
        jdbc.sql("DELETE FROM portfolio_outbox").update();
        var outbox = new Outbox(jdbc,"portfolio_outbox");
        var first = new Outbox.Event(UUID.randomUUID(),TOPIC,"crash-aggregate",1,"first");
        var second = new Outbox.Event(UUID.randomUUID(),TOPIC,"crash-aggregate",2,"second");
        outbox.append(first);
        outbox.append(second);
        var connection = new KafkaConnection(KAFKA.getBootstrapServers(),"PLAINTEXT","","",false);
        try (var sender=connection.producer(); var consumer=connection.consumer("observe-"+UUID.randomUUID())) {
            var fail = new PollingRelay(outbox,tx,event -> {
                assertEquals(first,event);
                sender.send(event);
                throw new IllegalStateException("after ACK, before DB commit");
            },8);
            assertEquals("after ACK, before DB commit",assertThrows(IllegalStateException.class,fail::once).getMessage());
            assertFalse(published(first.id()));
            var relay=new PollingRelay(outbox,tx,sender,8);
            assertTrue(relay.once());
            assertTrue(published(first.id()));
            assertTrue(relay.once());
            assertTrue(published(second.id()));
            var partition=new TopicPartition(TOPIC,0);
            consumer.assign(List.of(partition));
            consumer.seekToBeginning(List.of(partition));
            var received=new ArrayList<String>();
            long deadline=System.nanoTime()+Duration.ofSeconds(15).toNanos();
            while(received.size()<3 && System.nanoTime()<deadline) {
                for(var entry:consumer.poll(Duration.ofMillis(200))) {
                    if (entry.key().equals(first.key())) received.add(new String(entry.headers().lastHeader("event-id").value(),StandardCharsets.US_ASCII)+":"+entry.value());
                }
            }
            assertEquals(List.of(first.id()+":first",first.id()+":first",second.id()+":second"),received);
        }
    }

    @Test void commitBeforeOffsetSurvivesConsumerRestartAndPoisonGoesToDlq() throws Exception {
        final String topic="fixture-inbox.v1";
        final var connection=new KafkaConnection(KAFKA.getBootstrapServers(),"PLAINTEXT","","",false);
        var first=new Outbox.Event(UUID.randomUUID(),topic,"account-fixture",1,"confirmed");
        var bad=new Outbox.Event(UUID.randomUUID(),topic,"account-fixture",2,"reject");
        var second=new Outbox.Event(UUID.randomUUID(),topic,"account-fixture",3,"confirmed");
        var inbox=new Inbox(jdbc,"fixture_inbox");
        KafkaInboxPoller.Handler apply=entry -> {
            if (entry.value().equals("reject")) return KafkaInboxPoller.Disposition.REJECTED;
            return tx.execute(status -> {
                var id=KafkaInboxPoller.eventId(entry);
                if (inbox.observe(id,entry.key(),entry.value())==Inbox.Seen.FIRST) {
                    jdbc.sql("INSERT INTO fixture_effect(event_id) VALUES(:id)").param("id",id).update();
                }
                return KafkaInboxPoller.Disposition.APPLIED;
            });
        };
        var group="fixture-restart-"+UUID.randomUUID();
        try (var sender=connection.producer()) {
            sender.send(first); sender.send(bad); sender.send(second);
            try (var before=new KafkaInboxPoller(connection,group,List.of(topic),sender,entry -> {
                assertEquals(first.id(),KafkaInboxPoller.eventId(entry));
                apply.record(entry);
                throw new IllegalStateException("fixture crash after consumer DB commit");
            })) {
                long deadline=System.nanoTime()+Duration.ofSeconds(18).toNanos();
                boolean interrupted=false;
                while (!interrupted && System.nanoTime()<deadline) {
                    try { before.once(); }
                    catch (IllegalStateException ex) {
                        assertEquals("fixture crash after consumer DB commit",ex.getCause().getMessage());
                        interrupted=true;
                    }
                }
                assertTrue(interrupted,"consumer must actually reach the post-commit crash");
            }
            assertEquals(1,effectCount(first.id())); assertEquals(0,effectCount(second.id()));
            var repeats=new java.util.concurrent.atomic.AtomicInteger();
            try (var after=new KafkaInboxPoller(connection,group,List.of(topic),sender,entry -> {
                if (KafkaInboxPoller.eventId(entry).equals(first.id())) repeats.incrementAndGet();
                return apply.record(entry);
            })) {
                long deadline=System.nanoTime()+Duration.ofSeconds(18).toNanos();
                while (effectCount(second.id())==0 && System.nanoTime()<deadline) after.once();
            }
            assertEquals(1,repeats.get()); assertEquals(1,effectCount(first.id())); assertEquals(1,effectCount(second.id()));
            assertEquals(0,effectCount(bad.id()));
            try (var observe=connection.consumer("observe-dlq-"+UUID.randomUUID())) {
                var dlq=new TopicPartition(topic+".dlq",0);
                observe.assign(List.of(dlq)); observe.seekToBeginning(List.of(dlq));
                assertEquals("REJECTED:"+topic+":0:1",observe.poll(Duration.ofSeconds(6)).iterator().next().value());
            }
        }
    }

    @Test void permanentRecordDataErrorParksOnlyAfterDlqAckAndDoesNotCommitItsEffect() throws Exception {
        final String topic="fixture-invalid-data.v1";
        createTopics(topic,topic+".dlq");
        var connection=new KafkaConnection(KAFKA.getBootstrapServers(),"PLAINTEXT","","",false);
        var bad=new Outbox.Event(UUID.randomUUID(),topic,"same-account",1,"32768");
        var good=new Outbox.Event(UUID.randomUUID(),topic,"same-account",2,"2");
        var group="fixture-invalid-"+UUID.randomUUID();
        var dlqAttempts=new java.util.concurrent.atomic.AtomicInteger();
        try (var sender=connection.producer();
             var poller=new KafkaInboxPoller(connection,group,List.of(topic),event -> {
                 if (dlqAttempts.incrementAndGet()==1) throw new PollingRelay.SendFailed(new IllegalStateException("fixture DLQ outage"));
                 sender.send(event);
             }, entry -> tx.execute(status -> {
                 var id=KafkaInboxPoller.eventId(entry);
                 jdbc.sql("INSERT INTO fixture_effect(event_id) VALUES(:id)").param("id",id).update();
                 jdbc.sql("SELECT CAST(:number AS SMALLINT)").param("number",entry.value()).query(Integer.class).single();
                 return KafkaInboxPoller.Disposition.APPLIED;
             }))) {
            sender.send(bad); sender.send(good);
            final var partition=new TopicPartition(topic,0);
            var deadline=System.nanoTime()+Duration.ofSeconds(10).toNanos();
            while (dlqAttempts.get()==0 && System.nanoTime()<deadline) poller.tick();
            assertEquals(1,dlqAttempts.get(),"persistent PostgreSQL data error must reach DLQ");
            assertEquals(0,effectCount(bad.id())); assertEquals(0,effectCount(good.id()));
            try (var observer=connection.consumer(group)) { assertNull(observer.committed(java.util.Set.of(partition)).get(partition)); }
            while (effectCount(good.id())==0 && System.nanoTime()<deadline) poller.tick();
            assertEquals(2,dlqAttempts.get()); assertEquals(0,effectCount(bad.id())); assertEquals(1,effectCount(good.id()));
            try (var observer=connection.consumer("observe-invalid-"+UUID.randomUUID())) {
                var dlq=new TopicPartition(topic+".dlq",0);
                observer.assign(List.of(dlq)); observer.seekToBeginning(List.of(dlq));
                assertEquals("INVALID_DATA:"+topic+":0:0",observer.poll(Duration.ofSeconds(5)).iterator().next().value());
            }
        }
    }

    @Test void temporaryDatabaseFailureRetainsOffsetAndRecoversWithoutDlq() throws Exception {
        final String topic="fixture-db-outage.v1";
        createTopics(topic);
        var connection=new KafkaConnection(KAFKA.getBootstrapServers(),"PLAINTEXT","","",false);
        var first=new Outbox.Event(UUID.randomUUID(),topic,"same-account",1,"first");
        var second=new Outbox.Event(UUID.randomUUID(),topic,"same-account",2,"second");
        var attempts=new java.util.concurrent.atomic.AtomicInteger();
        var recovered=new java.util.concurrent.atomic.AtomicBoolean();
        var inbox=new Inbox(jdbc,"fixture_inbox");
        var group="fixture-outage-"+UUID.randomUUID();
        try (var sender=connection.producer();
             var poller=new KafkaInboxPoller(connection,group,List.of(topic),event -> fail("Database outage is not poison"),
                     entry -> tx.execute(status -> {
                         var id=KafkaInboxPoller.eventId(entry);
                         if (inbox.observe(id,entry.key(),entry.value())==Inbox.Seen.FIRST) {
                             jdbc.sql("INSERT INTO fixture_effect(event_id) VALUES(:id)").param("id",id).update();
                         }
                         attempts.incrementAndGet();
                         if (!recovered.get()) throw new org.springframework.dao.TransientDataAccessResourceException("fixture outage");
                         return KafkaInboxPoller.Disposition.APPLIED;
                     }))) {
            sender.send(first); sender.send(second);
            long deadline=System.nanoTime()+Duration.ofSeconds(10).toNanos();
            while (attempts.get()==0 && System.nanoTime()<deadline) poller.tick();
            assertEquals(1,attempts.get());
            assertEquals(0,effectCount(first.id())); assertEquals(0,effectCount(second.id()));
            try (var observer=connection.consumer(group)) {
                var partition=new TopicPartition(topic,0);
                assertNull(observer.committed(java.util.Set.of(partition)).get(partition));
            }
            recovered.set(true);
            while (effectCount(second.id())==0 && System.nanoTime()<deadline) poller.tick();
            assertEquals(1,effectCount(first.id())); assertEquals(1,effectCount(second.id()));
        }
    }

    private static void createTopics(String... topics) throws Exception {
        try (var admin=Admin.create(Map.of("bootstrap.servers",KAFKA.getBootstrapServers()))) {
            admin.createTopics(java.util.Arrays.stream(topics).map(topic -> new NewTopic(topic,1,(short) 1)).toList())
                    .all().get(15,TimeUnit.SECONDS);
        }
    }

    private int effectCount(UUID event) {
        return jdbc.sql("SELECT count(*) FROM fixture_effect WHERE event_id=:id").param("id",event).query(Integer.class).single();
    }

    @Test void committedBrokerPageTravelsToPortfolioAndAcknowledgementTravelsBack() throws Exception {
        jdbc.sql("DELETE FROM portfolio_outbox").update();
        var ds=new DriverManagerDataSource(BROKER_DB.getJdbcUrl(),BROKER_DB.getUsername(),BROKER_DB.getPassword());
        Flyway.configure().dataSource(ds).schemas("broker_sync").locations("classpath:db/broker/migration").load().migrate();
        var brokerJdbc=JdbcClient.create(ds);
        var brokerTx=new TransactionTemplate(new DataSourceTransactionManager(ds));
        var json=new ObjectMapper();
        var current=new BrokerImportInbox(jdbc,json,tx,null);
        var staging=new com.mikhail.brokersync.ImportStaging(brokerJdbc,json);
        var acks=new com.mikhail.brokersync.ImportAckInbox(brokerJdbc,brokerTx,json);
        var account=UUID.randomUUID(); var run=UUID.randomUUID(); var context=Inbox.hash("isolated-fixture");
        assertTrue(current.authorize(seedAccount(account),account,run,1,context,"bootstrap"));
        brokerTx.executeWithoutResult(status -> {
            assertEquals(com.mikhail.brokersync.ImportStaging.Result.STORED,staging.start(account,run,1,context,"bootstrap"));
            assertEquals(com.mikhail.brokersync.ImportStaging.Result.STORED,staging.stage(run,1,null,true,List.of()));
            assertEquals(com.mikhail.brokersync.ImportStaging.Result.STORED,staging.seal(run,true));
        });
        assertTrue(jdbc.sql("SELECT status FROM broker_import_run WHERE run_id=:run").param("run",run).query(String.class).optional().isEmpty());
        var connection=new KafkaConnection(KAFKA.getBootstrapServers(),"PLAINTEXT","","",false);
        try (var sender=connection.producer();
             var receiver=new KafkaInboxPoller(connection,"import-receiver-fixture",List.of(BrokerImportV1.PAGE,BrokerImportV1.TERMINAL,BrokerImportV1.CONFLICT),sender,current::record);
             var ackReader=new KafkaInboxPoller(connection,"import-ack-fixture",List.of(BrokerImportV1.ACK),sender,acks::record)) {
            var brokerRelay=new PollingRelay(new Outbox(brokerJdbc,"broker_sync.outbox"),brokerTx,sender,8);
            while (brokerRelay.once()) { /* fixture: two committed envelopes */ }
            long deadline=System.nanoTime()+Duration.ofSeconds(18).toNanos();
            while (jdbc.sql("SELECT status FROM broker_import_run WHERE run_id=:run").param("run",run).query(String.class).optional()
                    .filter("empty"::equals).isEmpty() && System.nanoTime()<deadline) receiver.once();
            assertEquals("empty:proved_empty_transport_not_reconciled",runStatus(run));
            var portfolioRelay=new PollingRelay(new Outbox(jdbc,"portfolio_outbox"),tx,sender,8);
            while (portfolioRelay.once()) { /* fixture: page and terminal receipts */ }
            var progress=new com.mikhail.brokersync.ImportDeliveryProgress(brokerJdbc);
            deadline=System.nanoTime()+Duration.ofSeconds(18).toNanos();
            while (progress.load(run).orElseThrow().received()<2 && System.nanoTime()<deadline) ackReader.once();
            var observed=progress.load(run).orElseThrow();
            assertEquals(1,observed.stagedPages()); assertEquals(2,observed.published()); assertEquals(2,observed.received());
            assertTrue(observed.sealed()); assertFalse(observed.conflict());
            assertEquals(com.mikhail.brokersync.ImportStaging.Result.CONFLICT,
                    brokerTx.execute(status -> staging.seal(run,false)));
            assertTrue(brokerRelay.once());
            deadline=System.nanoTime()+Duration.ofSeconds(18).toNanos();
            while (!runStatus(run).equals("conflict:sender_conflict") && System.nanoTime()<deadline) receiver.once();
            assertEquals("conflict:sender_conflict",runStatus(run));
        }
        assertTrue(brokerJdbc.sql("SELECT to_regclass('public.ledger_operation') IS NULL").query(Boolean.class).single());
        assertTrue(jdbc.sql("SELECT to_regclass('broker_sync.raw_observation') IS NULL").query(Boolean.class).single());
    }

    @Test void longManifestTravelsToPortfolioAndReturnsAnExactReceipt() throws Exception {
        var ds=new DriverManagerDataSource(BROKER_DB.getJdbcUrl(),BROKER_DB.getUsername(),BROKER_DB.getPassword());
        Flyway.configure().dataSource(ds).schemas("broker_sync").locations("classpath:db/broker/migration").load().migrate();
        var brokerJdbc=JdbcClient.create(ds);
        var brokerTx=new TransactionTemplate(new DataSourceTransactionManager(ds));
        var json=new ObjectMapper();
        var receiver=new BrokerImportInbox(jdbc,json,tx,null);
        var staging=new com.mikhail.brokersync.ImportStaging(brokerJdbc,json);
        var acks=new com.mikhail.brokersync.ImportAckInbox(brokerJdbc,brokerTx,json);
        var account=UUID.randomUUID(); var run=UUID.randomUUID(); var context=Inbox.hash("long-manifest-fixture");
        assertTrue(receiver.authorize(seedAccount(account),account,run,1,context,"bootstrap"));
        int pageCount=12_000;
        brokerTx.executeWithoutResult(status -> {
            assertEquals(com.mikhail.brokersync.ImportStaging.Result.STORED,staging.start(account,run,1,context,"bootstrap"));
            // Bulk seed the already committed prefix; the last page, terminal and ACK use the production path.
            String previous=null;
            var digests=new ArrayList<String>();
            for (int seq=1;seq<pageCount;seq++) {
                previous=ImportDigests.page(context,seq,previous,false,List.of());
                digests.add(previous);
            }
            var prefix=String.join(",",digests);
            brokerJdbc.sql("""
                    INSERT INTO broker_sync.import_page(run_id,sequence,digest,event_id)
                    SELECT :run, seq, digest, gen_random_uuid()
                    FROM unnest(string_to_array(:digests,',')) WITH ORDINALITY p(digest,seq)
                    """).param("run",run).param("digests",prefix).update();
            brokerJdbc.sql("UPDATE broker_sync.import_run SET checkpoint=:seq,last_digest=:digest WHERE run_id=:run")
                    .param("seq",pageCount-1).param("digest",previous).param("run",run).update();
            assertEquals(com.mikhail.brokersync.ImportStaging.Result.STORED,staging.stage(run,pageCount,previous,true,List.of()));
            assertEquals(com.mikhail.brokersync.ImportStaging.Result.STORED,staging.seal(run,true));
            assertEquals(com.mikhail.brokersync.ImportStaging.Result.REPEAT,staging.seal(run,true));
        });
        var connection=new KafkaConnection(KAFKA.getBootstrapServers(),"PLAINTEXT","","",false);
        try (var sender=connection.producer();
             var consumer=new KafkaInboxPoller(connection,"long-import-"+run,List.of(BrokerImportV1.PAGE,BrokerImportV1.TERMINAL),sender,entry -> {
                 if (!account.toString().equals(entry.key())) return KafkaInboxPoller.Disposition.APPLIED;
                 assertEquals(KafkaInboxPoller.Disposition.APPLIED,receiver.record(entry),
                         () -> entry.topic()+" cannot deliver "+entry.value().length()+" characters");
                 return KafkaInboxPoller.Disposition.APPLIED;
             });
             var ackReader=new KafkaInboxPoller(connection,"long-ack-"+run,List.of(BrokerImportV1.ACK),sender,
                     entry -> account.toString().equals(entry.key()) ? acks.record(entry) : KafkaInboxPoller.Disposition.APPLIED)) {
            var brokerRelay=new PollingRelay(new Outbox(brokerJdbc,"broker_sync.outbox"),brokerTx,sender,8);
            while (brokerRelay.once()) { /* drain committed outbox */ }
            long deadline=System.nanoTime()+Duration.ofSeconds(18).toNanos();
            while (jdbc.sql("SELECT count(*) FROM broker_import_page WHERE run_id=:run").param("run",run).query(Integer.class).single()!=1
                    || jdbc.sql("SELECT terminal_payload FROM broker_import_run WHERE run_id=:run AND terminal_payload IS NOT NULL")
                    .param("run",run).query(String.class).optional().isEmpty()) {
                assertTrue(System.nanoTime()<deadline,"last page and terminal were not both persisted");
                consumer.once();
            }
            assertEquals("pending:missing_pages",runStatus(run));
            int tick=0;
            var portfolioRelay=new PollingRelay(new Outbox(jdbc,"portfolio_outbox"),tx,sender,8);
            while (tick++<100 && portfolioRelay.once()) { /* publish receipts */ }
            var progress=new com.mikhail.brokersync.ImportDeliveryProgress(brokerJdbc);
            deadline=System.nanoTime()+Duration.ofSeconds(18).toNanos();
            while (progress.load(run).orElseThrow().received()<2 && System.nanoTime()<deadline) ackReader.once();
            var delivered=progress.load(run).orElseThrow();
            assertEquals(pageCount,delivered.stagedPages());
            assertEquals(2,delivered.received());
            assertTrue(brokerJdbc.sql("""
                    SELECT EXISTS(SELECT FROM broker_sync.import_ack a JOIN broker_sync.outbox o ON o.event_id=a.source_event_id
                      WHERE o.partition_key=:key AND o.topic=:topic AND a.outcome='received')
                    """).param("key",account.toString()).param("topic",BrokerImportV1.TERMINAL).query(Boolean.class).single());
        }
    }

    private long seedAccount(UUID account) {
        var ledger=UUID.randomUUID();
        long owner=jdbc.sql("INSERT INTO users(email,password_hash) VALUES (:email,'fixture') RETURNING id")
                .param("email",account+"@example.invalid").query(Long.class).single();
        jdbc.sql("INSERT INTO ledger_account(id,owner_id,mode) VALUES(:account,:owner,'BROKER')")
                .param("account",account).param("owner",owner).update();
        jdbc.sql("INSERT INTO account_ledger(id,account_id) VALUES(:ledger,:account)").param("ledger",ledger).param("account",account).update();
        jdbc.sql("INSERT INTO ledger_broker_scope(ledger_id,broker,environment) VALUES(:ledger,'fixture','SANDBOX')").param("ledger",ledger).update();
        return owner;
    }

    @Test void delayedEmptyPageConflictingManifestAndRevokedRunStayDistinguishable() {
        var json=new ObjectMapper();
        var inbox=new BrokerImportInbox(jdbc,json,tx,null);
        var account=UUID.randomUUID(); var ledger=UUID.randomUUID(); var run=UUID.randomUUID();
        long owner=jdbc.sql("INSERT INTO users(email,password_hash) VALUES (:email,'fixture') RETURNING id")
                .param("email",account+"@example.invalid").query(Long.class).single();
        jdbc.sql("INSERT INTO ledger_account(id,owner_id,mode) VALUES(:account,:owner,'BROKER')")
                .param("account",account).param("owner",owner).update();
        jdbc.sql("INSERT INTO account_ledger(id,account_id) VALUES(:ledger,:account)").param("ledger",ledger).param("account",account).update();
        jdbc.sql("INSERT INTO ledger_broker_scope(ledger_id,broker,environment) VALUES(:ledger,'fixture','SANDBOX')").param("ledger",ledger).update();
        var context=Inbox.hash("proved source context");
        assertFalse(inbox.authorize(owner+100000,account,run,1,context,"bootstrap"));
        assertTrue(inbox.authorize(owner,account,run,1,context,"bootstrap"));
        var pageDigest=ImportDigests.page(context,1,null,true,List.of());
        var page=new BrokerImportV1(1,UUID.randomUUID(),account,run,1,run,context,"bootstrap",1,null,pageDigest,List.of(),true,false,List.of());
        var terminal=terminal(account,run,context,pageDigest,true);
        assertEquals(KafkaInboxPoller.Disposition.APPLIED,inbox.record(importRecord(json,terminal,BrokerImportV1.TERMINAL)));
        assertEquals("pending:missing_pages",runStatus(run));
        tx.executeWithoutResult(status -> {
            assertEquals(KafkaInboxPoller.Disposition.APPLIED,inbox.record(importRecord(json,page,BrokerImportV1.PAGE)));
            assertEquals("empty:proved_empty_transport_not_reconciled",runStatus(run));
            status.setRollbackOnly();
        });
        assertEquals("pending:missing_pages",runStatus(run));
        var pageRecord=importRecord(json,page,BrokerImportV1.PAGE);
        assertEquals(KafkaInboxPoller.Disposition.APPLIED,inbox.record(pageRecord));
        assertEquals(KafkaInboxPoller.Disposition.APPLIED,inbox.record(pageRecord));
        assertEquals("empty:proved_empty_transport_not_reconciled",runStatus(run));
        assertEquals(2,jdbc.sql("SELECT count(*) FROM portfolio_outbox WHERE partition_key=:key AND topic=:topic")
                .param("key",account.toString()).param("topic",BrokerImportV1.ACK).query(Integer.class).single());
        assertEquals(KafkaInboxPoller.Disposition.REJECTED,inbox.record(importRecord(json,terminal(account,run,context,pageDigest,false),BrokerImportV1.TERMINAL)));
        assertEquals("conflict:terminal_conflict",runStatus(run));
        assertTrue(inbox.revoke(owner,account,run));
        assertFalse(inbox.authorize(owner,account,run,1,context,"bootstrap"));
        assertEquals(KafkaInboxPoller.Disposition.REJECTED,inbox.record(pageRecord));
        assertEquals("conflict:terminal_conflict",runStatus(run));
        assertEquals(0,jdbc.sql("SELECT count(*) FROM ledger_operation WHERE ledger_id=:ledger").param("ledger",ledger).query(Integer.class).single());
    }

    @Test void compactTerminalNeedsTheWholeLinkedChainAndRejectsAnUnrelatedPrefix() {
        var json=new ObjectMapper();
        var inbox=new BrokerImportInbox(jdbc,json,tx,null);
        for (boolean broken:List.of(false,true)) {
            var account=UUID.randomUUID(); var run=UUID.randomUUID(); var context=Inbox.hash("chain-fixture-"+run);
            assertTrue(inbox.authorize(seedAccount(account),account,run,1,context,"bootstrap"));
            var firstHash=ImportDigests.page(context,1,null,false,List.of());
            var previous=broken?Inbox.hash("different-prefix"):firstHash;
            var tip=ImportDigests.page(context,2,previous,true,List.of());
            var terminal=new BrokerImportV1(1,UUID.randomUUID(),account,run,1,run,context,"bootstrap",2,null,
                    ImportDigests.terminalChain(context,true,2,tip),List.of(),true,true,List.of(),tip);
            var tail=new BrokerImportV1(1,UUID.randomUUID(),account,run,1,run,context,"bootstrap",2,previous,tip,List.of(),true,false,List.of());
            var first=new BrokerImportV1(1,UUID.randomUUID(),account,run,1,run,context,"bootstrap",1,null,firstHash,List.of(),false,false,List.of());
            var seal=importRecord(json,terminal,BrokerImportV1.TERMINAL);
            assertEquals(KafkaInboxPoller.Disposition.APPLIED,inbox.record(seal));
            assertEquals(KafkaInboxPoller.Disposition.APPLIED,inbox.record(importRecord(json,tail,BrokerImportV1.PAGE)));
            assertEquals("pending:missing_pages",runStatus(run));
            assertEquals(broken?KafkaInboxPoller.Disposition.REJECTED:KafkaInboxPoller.Disposition.APPLIED,
                    inbox.record(importRecord(json,first,BrokerImportV1.PAGE)));
            assertEquals(broken?"conflict:page_set_conflict":"empty:proved_empty_transport_not_reconciled",runStatus(run));
            assertEquals(seal.value(),jdbc.sql("SELECT terminal_payload FROM broker_import_run WHERE run_id=:run")
                    .param("run",run).query(String.class).single());
            if (!broken) {
                var changed=new BrokerImportV1(1,UUID.randomUUID(),account,run,1,run,context,"bootstrap",2,null,
                        ImportDigests.terminalChain(context,false,2,tip),List.of(),true,false,List.of(),tip);
                assertEquals(KafkaInboxPoller.Disposition.REJECTED,inbox.record(importRecord(json,changed,BrokerImportV1.TERMINAL)));
                assertEquals("conflict:terminal_conflict",runStatus(run));
            }
        }
    }

    @Test void rejectedOldAuthorizationDoesNotReserveRunIdUnderRuntimeRole() {
        var a=UUID.randomUUID(); var ownerA=seedAccount(a);
        var b=UUID.randomUUID(); var ownerB=seedAccount(b);
        var context=Inbox.hash("receiver identity"); var proposed=UUID.randomUUID();
        assertTrue(authorizeAsRuntime(ownerA,a,UUID.randomUUID(),2,context));
        assertTrue(authorizeAsRuntime(ownerB,b,UUID.randomUUID(),1,context));
        assertFalse(authorizeAsRuntime(ownerA,a,proposed,1,context));
        assertTrue(authorizeAsRuntime(ownerB,b,proposed,2,context),
                "rejected old start on A must not reserve run ID for a valid start on B");
        assertEquals(b,jdbc.sql("SELECT account_id FROM broker_import_run_identity WHERE run_id=:run")
                .param("run",proposed).query(UUID.class).single());
    }

    @Test void concurrentEligibleAccountsCannotClaimTheSameRunId() throws Exception {
        var a=UUID.randomUUID(); var ownerA=seedAccount(a);
        var b=UUID.randomUUID(); var ownerB=seedAccount(b);
        var context=Inbox.hash("concurrent receiver identity"); var run=UUID.randomUUID();
        var ready=new java.util.concurrent.CountDownLatch(2);
        var start=new java.util.concurrent.CountDownLatch(1);
        try (var pool=java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var first=pool.submit(() -> { ready.countDown(); assertTrue(start.await(5,TimeUnit.SECONDS)); return authorizeAsRuntime(ownerA,a,run,1,context); });
            var second=pool.submit(() -> { ready.countDown(); assertTrue(start.await(5,TimeUnit.SECONDS)); return authorizeAsRuntime(ownerB,b,run,1,context); });
            assertTrue(ready.await(5,TimeUnit.SECONDS)); start.countDown();
            boolean wonA=first.get(10,TimeUnit.SECONDS), wonB=second.get(10,TimeUnit.SECONDS);
            assertNotEquals(wonA,wonB);
            assertEquals(wonA?a:b,jdbc.sql("SELECT account_id FROM broker_import_authority WHERE run_id=:run")
                    .param("run",run).query(UUID.class).single());
            assertTrue(authorizeAsRuntime(wonA?ownerB:ownerA,wonA?b:a,UUID.randomUUID(),1,context));
        }
    }

    private boolean authorizeAsRuntime(long owner,UUID account,UUID run,long generation,String context) {
        var receiver=new BrokerImportInbox(jdbc,new ObjectMapper(),tx,null);
        return tx.execute(status -> {
            jdbc.sql("SET LOCAL ROLE portfolio_runtime").update();
            return receiver.authorize(owner,account,run,generation,context,"bootstrap");
        }).booleanValue();
    }

    @Test void firstTerminalSurvivesBothConflictDeliveryOrdersAndExactRepeat() {
        var json=new ObjectMapper(); var receiver=new BrokerImportInbox(jdbc,json,tx,null);
        for (boolean conflictFirst:List.of(true,false)) {
            var account=UUID.randomUUID(); var run=UUID.randomUUID(); var owner=seedAccount(account);
            var context=Inbox.hash("cross-topic-order:"+run);
            assertTrue(authorizeAsRuntime(owner,account,run,1,context));
            var tip=ImportDigests.page(context,1,null,true,List.of());
            var seal=importRecord(json,new BrokerImportV1(1,UUID.randomUUID(),account,run,1,run,context,"bootstrap",1,null,
                    ImportDigests.terminalChain(context,true,1,tip),List.of(),true,true,List.of(),tip),BrokerImportV1.TERMINAL);
            var contradiction=importRecord(json,new BrokerImportV1(1,UUID.randomUUID(),account,run,1,run,context,"bootstrap",1,null,
                    ImportDigests.conflict(context),List.of(),false,false,List.of()),BrokerImportV1.CONFLICT);
            var events=conflictFirst?List.of(contradiction,seal):List.of(seal,contradiction);
            for (var event:events) tx.execute(status -> {
                jdbc.sql("SET LOCAL ROLE portfolio_runtime").update();
                return receiver.record(event);
            });
            assertTrue(runStatus(run).startsWith("conflict:"));
            assertEquals(seal.value(),jdbc.sql("SELECT terminal_payload FROM broker_import_run WHERE run_id=:run AND terminal_payload IS NOT NULL")
                    .param("run",run).query(String.class).optional().orElse(null),"original terminal must survive either cross-topic order");
            assertEquals(KafkaInboxPoller.Disposition.APPLIED,receiver.record(seal));
            assertEquals(KafkaInboxPoller.Disposition.APPLIED,receiver.record(contradiction));
            var page=importRecord(json,new BrokerImportV1(1,UUID.randomUUID(),account,run,1,run,context,"bootstrap",1,null,
                    tip,List.of(),true,false,List.of()),BrokerImportV1.PAGE);
            assertEquals(KafkaInboxPoller.Disposition.REJECTED,receiver.record(page));
            assertEquals("conflict:sender_conflict",runStatus(run));
            assertEquals(seal.value(),jdbc.sql("SELECT terminal_payload FROM broker_import_run WHERE run_id=:run")
                    .param("run",run).query(String.class).single());
            assertEquals(1,jdbc.sql("SELECT count(*) FROM portfolio_outbox WHERE partition_key=:key AND topic=:topic")
                    .param("key",account.toString()).param("topic",BrokerImportV1.ACK).query(Integer.class).single());
        }
    }

    @Test void rejectedFirstTerminalStaysRejectedIfDlqAckWasLost() {
        var json=new ObjectMapper(); var receiver=new BrokerImportInbox(jdbc,json,tx,null);
        var account=UUID.randomUUID(); var run=UUID.randomUUID(); var owner=seedAccount(account);
        var context=Inbox.hash("terminal before incompatible chain witness");
        assertTrue(authorizeAsRuntime(owner,account,run,1,context));
        var pageHash=ImportDigests.page(context,1,null,true,List.of());
        var page=importRecord(json,new BrokerImportV1(1,UUID.randomUUID(),account,run,1,run,context,"bootstrap",1,null,
                pageHash,List.of(),true,false,List.of()),BrokerImportV1.PAGE);
        assertEquals(KafkaInboxPoller.Disposition.APPLIED,receiver.record(page));
        var wrongTip=Inbox.hash("different last page");
        var seal=importRecord(json,new BrokerImportV1(1,UUID.randomUUID(),account,run,1,run,context,"bootstrap",1,null,
                ImportDigests.terminalChain(context,true,1,wrongTip),List.of(),true,true,List.of(),wrongTip),BrokerImportV1.TERMINAL);
        assertEquals(KafkaInboxPoller.Disposition.REJECTED,receiver.record(seal));
        assertEquals("conflict:page_set_conflict",runStatus(run));
        assertEquals(seal.value(),jdbc.sql("SELECT terminal_payload FROM broker_import_run WHERE run_id=:run")
                .param("run",run).query(String.class).single());
        assertEquals(KafkaInboxPoller.Disposition.REJECTED,receiver.record(seal),
                "re-reading after a lost DLQ acknowledgement must not silently commit a rejected terminal");
    }

    @Test void unknownFailureStopsAfterBudgetAndRestartReplaysUncommittedHead() throws Exception {
        final String topic="fixture-intervention.v1";
        final String otherTopic="fixture-intervention-control.v1";
        createTopics(topic,otherTopic);
        var connection=new KafkaConnection(KAFKA.getBootstrapServers(),"PLAINTEXT","","",false);
        var group="fixture-intervention-"+UUID.randomUUID();
        var partition=new TopicPartition(topic,0);
        var first=new Outbox.Event(UUID.randomUUID(),topic,"account",1,"first");
        var second=new Outbox.Event(UUID.randomUUID(),topic,"account",2,"second");
        var attempts=new java.util.concurrent.atomic.AtomicInteger();
        var control=new Outbox.Event(UUID.randomUUID(),otherTopic,"control",1,"independent");
        var recovered=new java.util.concurrent.atomic.AtomicBoolean();
        KafkaInboxPoller.Handler handler=entry -> tx.execute(status -> {
            jdbc.sql("INSERT INTO fixture_effect(event_id) VALUES(:id)").param("id",KafkaInboxPoller.eventId(entry)).update();
            if (!topic.equals(entry.topic())) return KafkaInboxPoller.Disposition.APPLIED;
            attempts.incrementAndGet();
            if (!recovered.get()) throw new IllegalStateException("fixture unclassified failure");
            return KafkaInboxPoller.Disposition.APPLIED;
        });
        try (var sender=connection.producer()) {
            sender.send(first); sender.send(second);
            try (var poller=new KafkaInboxPoller(connection,group,List.of(topic,otherTopic),event -> fail("Unknown failure is not poison"),handler)) {
                long deadline=System.nanoTime()+Duration.ofSeconds(10).toNanos();
                while (attempts.get()<5 && System.nanoTime()<deadline) poller.tick();
                assertEquals(5,attempts.get());
                assertEquals(new KafkaInboxPoller.PartitionStatus(KafkaInboxPoller.State.INTERVENTION_REQUIRED,5,0L,2L),
                        poller.diagnostics().get(partition));
                sender.send(control);
                deadline=System.nanoTime()+Duration.ofSeconds(3).toNanos();
                while (System.nanoTime()<deadline) poller.tick();
                assertEquals(5,attempts.get(),"unknown exception must stop consuming retries after the budget");
                assertEquals(1,effectCount(control.id()),"an independent partition must keep progressing");
                assertEquals(0,effectCount(first.id())); assertEquals(0,effectCount(second.id()));
                try (var observer=connection.consumer(group)) { assertNull(observer.committed(java.util.Set.of(partition)).get(partition)); }
            }
            recovered.set(true);
            try (var poller=new KafkaInboxPoller(connection,group,List.of(topic,otherTopic),event -> fail("Recovered records are not poison"),handler)) {
                long deadline=System.nanoTime()+Duration.ofSeconds(10).toNanos();
                while (effectCount(second.id())==0 && System.nanoTime()<deadline) poller.tick();
                assertEquals(1,effectCount(first.id())); assertEquals(1,effectCount(second.id()));
                assertEquals(7,attempts.get());
                assertEquals(new KafkaInboxPoller.PartitionStatus(KafkaInboxPoller.State.RUNNING,0,null,0L),
                        poller.diagnostics().get(partition));
            }
        }
    }

    @Test void diagnosticsMeasureBacklogEvenWhenAllHandlersSucceed() throws Exception {
        final String topic="fixture-healthy-lag.v1";
        createTopics(topic);
        var connection=new KafkaConnection(KAFKA.getBootstrapServers(),"PLAINTEXT","","",false);
        var partition=new TopicPartition(topic,0);
        var applied=new java.util.concurrent.atomic.AtomicInteger();
        try (var sender=connection.producer();
             var poller=new KafkaInboxPoller(connection,"fixture-lag-"+UUID.randomUUID(),List.of(topic),
                     event -> fail("Accepted deliveries are not poison"), entry -> {
                         applied.incrementAndGet();
                         return KafkaInboxPoller.Disposition.APPLIED;
                     })) {
            for (int seq=1;seq<=12;seq++) sender.send(new Outbox.Event(UUID.randomUUID(),topic,"account",seq,"record"));
            long deadline=System.nanoTime()+Duration.ofSeconds(10).toNanos();
            while (applied.get()==0 && System.nanoTime()<deadline) poller.once();
            int afterFirstBatch=applied.get();
            assertTrue(afterFirstBatch>0 && afterFirstBatch<12);
            assertEquals(new KafkaInboxPoller.PartitionStatus(KafkaInboxPoller.State.RUNNING,0,null,12L-afterFirstBatch),
                    poller.diagnostics().get(partition));
            while (applied.get()<12 && System.nanoTime()<deadline) poller.once();
            assertEquals(12,applied.get());
            assertEquals(0L,poller.diagnostics().get(partition).lag());
        }
    }

    private static BrokerImportV1 terminal(UUID account,UUID run,String context,String pageDigest,boolean coverage) {
        return new BrokerImportV1(1,UUID.randomUUID(),account,run,1,run,context,"bootstrap",1,null,
                ImportDigests.terminal(context,coverage,List.of(pageDigest)),List.of(),true,coverage,List.of(pageDigest));
    }

    private static ConsumerRecord<String,String> importRecord(ObjectMapper json,BrokerImportV1 event,String topic) {
        var record=new ConsumerRecord<>(topic,0,0L,event.key(),json.writeValueAsString(event));
        record.headers().add("event-id",event.eventId().toString().getBytes(StandardCharsets.US_ASCII));
        return record;
    }

    private String runStatus(UUID run) {
        return jdbc.sql("SELECT status || ':' || reason FROM broker_import_run WHERE run_id=:run").param("run",run).query(String.class).single();
    }

    private boolean published(UUID id) {
        return jdbc.sql("SELECT published_at IS NOT NULL FROM portfolio_outbox WHERE event_id=:id").param("id",id).query(Boolean.class).single();
    }

    @Test void concurrentRelaysSkipTheLockedHeadWithoutOvertakingIt() throws Exception {
        jdbc.sql("DELETE FROM portfolio_outbox").update();
        var outbox=new Outbox(jdbc,"portfolio_outbox");
        var head=new Outbox.Event(UUID.randomUUID(),TOPIC,"same-key",1,"head");
        var tail=new Outbox.Event(UUID.randomUUID(),TOPIC,"same-key",2,"tail");
        var independent=new Outbox.Event(UUID.randomUUID(),TOPIC,"other-key",1,"independent");
        outbox.append(head); outbox.append(tail); outbox.append(independent);
        var locked=new java.util.concurrent.CountDownLatch(1);
        var release=new java.util.concurrent.CountDownLatch(1);
        var sent=new java.util.concurrent.CopyOnWriteArrayList<Outbox.Event>();
        var first=new PollingRelay(outbox,tx,event -> {
            assertEquals(head,event);
            locked.countDown();
            try { assertTrue(release.await(8,TimeUnit.SECONDS)); }
            catch (InterruptedException stopped) { Thread.currentThread().interrupt(); throw new IllegalStateException(stopped); }
            sent.add(event);
        },8);
        var second=new PollingRelay(outbox,tx,sent::add,8);
        try (var executor=java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var attempt=executor.submit(first::once);
            try {
                assertTrue(locked.await(8,TimeUnit.SECONDS));
                assertTrue(executor.submit(second::once).get(5,TimeUnit.SECONDS));
                assertFalse(executor.submit(second::once).get(5,TimeUnit.SECONDS));
                assertEquals(List.of(independent),sent);
            } finally { release.countDown(); }
            assertTrue(attempt.get(5,TimeUnit.SECONDS));
        }
        assertTrue(second.once());
        assertEquals(List.of(independent,head,tail),sent);
    }

    @Test void exhaustedPublisherBlocksOnlyItsOwnKeyAndCanBeReplayedWithoutChangingIdentity() {
        jdbc.sql("DELETE FROM portfolio_outbox").update();
        var outbox=new Outbox(jdbc,"portfolio_outbox");
        var parked=new Outbox.Event(UUID.randomUUID(),TOPIC,"stalled",1,"original");
        var following=new Outbox.Event(UUID.randomUUID(),TOPIC,"stalled",2,"following");
        var independent=new Outbox.Event(UUID.randomUUID(),TOPIC,"independent",1,"separate");
        outbox.append(parked); outbox.append(following);
        var failure=new PollingRelay(outbox,tx,event -> {
            assertEquals(parked,event);
            throw new PollingRelay.SendFailed(new IllegalStateException("fixture unavailable"));
        },1);
        assertTrue(failure.once()); assertFalse(failure.once());
        assertEquals(1,failure.backlog().parked()); assertEquals(1,failure.backlog().pending());
        outbox.append(independent);
        var sent=new ArrayList<Outbox.Event>();
        var relay=new PollingRelay(outbox,tx,sent::add,1);
        assertTrue(relay.once()); assertFalse(relay.once());
        assertEquals(List.of(independent),sent);
        jdbc.sql("UPDATE portfolio_outbox SET dead_at=NULL,attempts=0,next_attempt_at=statement_timestamp() WHERE event_id=:id")
                .param("id",parked.id()).update();
        assertTrue(relay.once()); assertTrue(relay.once()); assertFalse(relay.once());
        assertEquals(List.of(independent,parked,following),sent);
    }

    @Test void productionRejectsPlaintextAndMissingWorkloadIdentityBeforeAnyConnection() {
        assertThrows(IllegalArgumentException.class, () -> new KafkaConnection("127.0.0.1:1","PLAINTEXT","","",true));
        assertThrows(IllegalArgumentException.class, () -> new KafkaConnection("127.0.0.1:1","SASL_SSL","SCRAM-SHA-512","",true));
    }

    @Test void relayCanPersistDeliveryStateWithoutChangingTheEnvelope() {
        var id = UUID.randomUUID();
        jdbc.sql("INSERT INTO portfolio_outbox (event_id,topic,partition_key,aggregate_sequence,payload) VALUES (:id,:topic,'relay',1,'fixture')")
                .param("id", id).param("topic", TOPIC).update();
        jdbc.sql("UPDATE portfolio_outbox SET published_at=statement_timestamp() WHERE event_id=:id").param("id",id).update();
        assertTrue(jdbc.sql("SELECT EXISTS (SELECT FROM information_schema.columns WHERE table_name='portfolio_outbox' AND column_name='published_at')")
                .query(Boolean.class).single(), "Kafka ACK needs a durable delivery state distinct from the immutable envelope");
    }
}
