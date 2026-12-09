package com.mikhail.brokersync;

import com.mikhail.common.events.BrokerImportV1;
import com.mikhail.events.Inbox;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(properties="spring.flyway.locations=classpath:db/broker/migration,classpath:db/broker/roles")
@Testcontainers
class BrokerStagingRecoveryTest {
    @Container static final PostgreSQLContainer<?> PG=new PostgreSQLContainer<>("postgres:17-alpine").withInitScript("broker-runtime-fixture.sql");
    @DynamicPropertySource static void db(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url",PG::getJdbcUrl); r.add("spring.datasource.username",PG::getUsername);
        r.add("spring.datasource.password",PG::getPassword);
    }
    @Autowired ImportStaging staging;
    @Autowired JdbcClient jdbc;
    @Autowired TransactionTemplate tx;

    @Test void rollbackCheckpointWithPageAndOutboxThenCommitAnEmptyPageAndImmutableTerminal() {
        var account=UUID.randomUUID(); var run=UUID.randomUUID(); var context=Inbox.hash("authorized-fixture");
        assertEquals(ImportStaging.Result.STORED,staging.start(account,run,1,context,"bootstrap"));
        tx.executeWithoutResult(status -> {
            assertEquals(ImportStaging.Result.STORED,staging.stage(run,1,null,true,List.of()));
            assertEquals(1,checkpoint(run)); assertEquals(1,messages(account));
            status.setRollbackOnly();
        });
        assertEquals(0,checkpoint(run)); assertEquals(0,messages(account));
        assertEquals(ImportStaging.Result.STORED,staging.stage(run,1,null,true,List.of()));
        assertEquals(ImportStaging.Result.STORED,staging.seal(run,false));
        assertEquals(ImportStaging.Result.REPEAT,staging.seal(run,false));
        assertEquals(ImportStaging.Result.CONFLICT,staging.seal(run,true));
        assertEquals(1,checkpoint(run)); assertEquals(3,messages(account));
        assertEquals(1,jdbc.sql("SELECT count(*) FROM broker_sync.outbox WHERE partition_key=:key AND topic=:topic")
                .param("key",account.toString()).param("topic",BrokerImportV1.PAGE).query(Integer.class).single());
        var next=UUID.randomUUID();
        assertEquals(ImportStaging.Result.STORED,staging.start(account,next,2,context,"live"));
        assertEquals(ImportStaging.Result.REPEAT,staging.start(account,run,1,context,"bootstrap"));
        assertEquals(ImportStaging.Result.FENCED,staging.stage(run,2,context,true,List.of()));
        assertEquals(0,checkpoint(next));
    }

    @Test void rejectedFirstGenerationLeavesNoAccountFence() {
        var account=UUID.randomUUID();
        var context=Inbox.hash("isolated-generation-fixture");
        long tooLarge=(long) Integer.MAX_VALUE+1;
        assertEquals(ImportStaging.Result.FENCED,staging.start(account,UUID.randomUUID(),tooLarge,context,"bootstrap"));
        var fence=jdbc.sql("SELECT generation FROM broker_sync.import_account WHERE account_id=:account")
                .param("account",account).query(Long.class).optional();
        var run=UUID.randomUUID();
        assertEquals(ImportStaging.Result.STORED,staging.start(account,run,1,context,"bootstrap"),
                () -> "Rejected generation left a fence: "+fence);
        assertTrue(fence.isEmpty());
        assertEquals(0,checkpoint(run));
        assertEquals(0,messages(account));
    }

    @Test void rolesPermitOwnStagingButCannotRewriteWireOrReadForeignOwnerData() {
        var account=UUID.randomUUID(); var run=UUID.randomUUID();
        jdbc.sql("CREATE TABLE public.other_service_fixture(value TEXT)").update();
        jdbc.sql("REVOKE ALL ON public.other_service_fixture FROM PUBLIC").update();
        tx.executeWithoutResult(status -> {
            jdbc.sql("SET LOCAL ROLE broker_runtime").update();
            assertEquals("broker_runtime",jdbc.sql("SELECT current_user").query(String.class).single());
            assertEquals(ImportStaging.Result.STORED,staging.start(account,run,1,Inbox.hash("scoped fixture"),"bootstrap"));
            assertEquals(ImportStaging.Result.STORED,staging.stage(run,1,null,true,List.of()));
            assertEquals(1,messages(account));
        });
        for (String sql: List.of("UPDATE broker_sync.outbox SET payload='tampered'", "SELECT * FROM public.other_service_fixture")) {
            var rejection=assertThrows(org.springframework.dao.DataAccessException.class, () -> tx.executeWithoutResult(status -> {
                jdbc.sql("SET LOCAL ROLE broker_runtime").update();
                try {
                    if (sql.startsWith("SELECT")) jdbc.sql(sql).query(String.class).list();
                    else jdbc.sql(sql).update();
                } finally { status.setRollbackOnly(); }
            }));
            assertEquals("42501",assertInstanceOf(java.sql.SQLException.class,rejection.getMostSpecificCause()).getSQLState());
        }
        assertEquals(1,checkpoint(run));
    }

    @Test void conflictingRunIdCannotFenceAnUnrelatedNewAccount() {
        var firstAccount=UUID.randomUUID();
        var secondAccount=UUID.randomUUID();
        var reused=UUID.randomUUID();
        var context=Inbox.hash("same-run-id-different-account");
        assertEquals(ImportStaging.Result.STORED,staging.start(firstAccount,reused,1,context,"bootstrap"));
        assertEquals(ImportStaging.Result.CONFLICT,staging.start(secondAccount,reused,100,context,"bootstrap"));
        var valid=UUID.randomUUID();
        assertEquals(ImportStaging.Result.STORED,staging.start(secondAccount,valid,1,context,"bootstrap"),
                "the conflicting run ID supplied by another account must not advance this account's fence");
        assertEquals(ImportStaging.Result.STORED,staging.stage(reused,1,null,true,List.of()));
        assertEquals(ImportStaging.Result.STORED,staging.stage(valid,1,null,true,List.of()));
    }

    @Test void databaseCanKeepCursorAndExactWireEvidenceWithTheConfirmedPage() {
        var columns = jdbc.sql("""
                SELECT column_name FROM information_schema.columns
                WHERE table_schema='broker_sync' AND table_name='import_acquired_page' AND data_type='bytea'
                """).query(String.class).list();
        assertTrue(columns.containsAll(List.of("next_cursor", "raw_page")), "Durable cursor and raw page storage is absent");
    }

    private int checkpoint(UUID run) {
        return jdbc.sql("SELECT checkpoint FROM broker_sync.import_run WHERE run_id=:run").param("run",run).query(Integer.class).single();
    }
    private int messages(UUID account) {
        return jdbc.sql("SELECT count(*) FROM broker_sync.outbox WHERE partition_key=:key").param("key",account.toString()).query(Integer.class).single();
    }
}
