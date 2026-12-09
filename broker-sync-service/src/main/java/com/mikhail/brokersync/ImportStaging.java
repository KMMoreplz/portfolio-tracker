package com.mikhail.brokersync;

import com.mikhail.common.events.BrokerImportV1;
import com.mikhail.events.ImportDigests;
import com.mikhail.events.Inbox;
import com.mikhail.events.Outbox;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.UUID;

/** Internal staging API. Legacy E4 entry points and the in-transaction primitives for acquisition. */
@Service
public class ImportStaging {
    public record Raw(UUID observationId,String evidence) {}
    record Run(UUID id,UUID account,long generation,String context,String mode,int checkpoint,String lastDigest,
               boolean exhausted,String terminal,boolean conflict) {}
    public enum Result { STORED, REPEAT, FENCED, CONFLICT }
    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final Outbox outbox;

    public ImportStaging(JdbcClient jdbc,ObjectMapper json) {
        this.jdbc=jdbc; this.json=json; this.outbox=new Outbox(jdbc,"broker_sync.outbox");
    }

    @Transactional(isolation=Isolation.READ_COMMITTED)
    public Result start(UUID account,UUID run,long generation,String context,String mode) {
        if (account==null || run==null || generation<1 || !BrokerImportV1.hex(context)
                || mode==null || !List.of("bootstrap","live","replay").contains(mode)) throw new IllegalArgumentException("Invalid import context");
        if (generation>BrokerImportV1.MAX_GENERATION) return Result.FENCED;
        // A run ID is global, even when two callers target different accounts.
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended(:key, 0))")
                .param("key","broker-sync:import-run:"+run).query((r,i) -> true).single();
        var existing=find(run);
        if (existing!=null) return existing.account().equals(account) && existing.generation()==generation
                && existing.context().equals(context) && existing.mode().equals(mode) ? Result.REPEAT : Result.CONFLICT;
        jdbc.sql("INSERT INTO broker_sync.import_account(account_id,generation) VALUES(:account,:generation) ON CONFLICT DO NOTHING")
                .param("account",account).param("generation",generation).update();
        long current=lockAccount(account);
        if (generation<current) return Result.FENCED;
        if (jdbc.sql("SELECT EXISTS(SELECT FROM broker_sync.import_run WHERE account_id=:account AND generation=:generation)")
                .param("account",account).param("generation",generation).query(Boolean.class).single()) return Result.FENCED;
        jdbc.sql("UPDATE broker_sync.import_account SET generation=:generation WHERE account_id=:account")
                .param("generation",generation).param("account",account).update();
        jdbc.sql("INSERT INTO broker_sync.import_run(run_id,account_id,generation,context_digest,mode) VALUES(:run,:account,:generation,:context,:mode)")
                .param("run",run).param("account",account).param("generation",generation).param("context",context).param("mode",mode).update();
        return Result.STORED;
    }

    @Transactional
    public Result stage(UUID runId,int seq,String previous,boolean last,List<Raw> records) {
        var run=current(runId);
        if (run==null || acquisition(runId)) return Result.FENCED;
        return stage(run,seq,previous,last,records,false);
    }

    Result stage(Run run,int seq,String previous,boolean last,List<Raw> records,boolean acquired) {
        var runId=run.id();
        if (run.conflict()) return Result.CONFLICT;
        if (records==null || records.size()>BrokerImportV1.MAX_OBSERVATIONS || seq<1
                || (seq==1 ? previous!=null : !BrokerImportV1.hex(previous))) throw new IllegalArgumentException("Invalid page shape");
        for (var raw:records) if (raw==null || raw.observationId()==null || raw.evidence()==null || raw.evidence().isEmpty()
                || (!acquired && raw.evidence().length()>65536)) throw new IllegalArgumentException("Invalid observation evidence");
        var normalized=records.stream().map(r -> new BrokerImportV1.Observation(r.observationId(),Inbox.hash(r.evidence()))).toList();
        if (normalized.stream().map(BrokerImportV1.Observation::observationId).distinct().count()!=records.size()) {
            throw new IllegalArgumentException("Duplicate observation reference in page");
        }
        var digest=ImportDigests.page(run.context(),seq,previous,last,normalized);
        var prior=jdbc.sql("SELECT digest FROM broker_sync.import_page WHERE run_id=:run AND sequence=:seq")
                .param("run",runId).param("seq",seq).query(String.class).optional();
        if (prior.isPresent()) return prior.get().equals(digest) ? Result.REPEAT : conflict(runId);
        if (run.exhausted() || seq!=run.checkpoint()+1 || !java.util.Objects.equals(previous,run.lastDigest())) return conflict(runId);
        var id=UUID.randomUUID();
        jdbc.sql("INSERT INTO broker_sync.import_page(run_id,sequence,digest,event_id) VALUES(:run,:seq,:digest,:id)")
                .param("run",runId).param("seq",seq).param("digest",digest).param("id",id).update();
        for (var raw:records) jdbc.sql("INSERT INTO broker_sync.raw_observation(run_id,sequence,observation_id,raw_evidence) VALUES(:run,:seq,:id,:raw)")
                .param("run",runId).param("seq",seq).param("id",raw.observationId()).param("raw",raw.evidence()).update();
        jdbc.sql("UPDATE broker_sync.import_run SET checkpoint=:seq,last_digest=:digest,exhausted=:last WHERE run_id=:run")
                .param("seq",seq).param("digest",digest).param("last",last).param("run",runId).update();
        append(run,BrokerImportV1.PAGE,new BrokerImportV1(1,id,run.account(),runId,run.generation(),runId,
                run.context(),run.mode(),seq,previous,digest,normalized,last,false,List.of()),seq);
        return Result.STORED;
    }

    @Transactional
    public Result seal(UUID runId,boolean coverageProved) {
        var run=current(runId);
        if (run==null || acquisition(runId)) return Result.FENCED;
        return seal(run,coverageProved);
    }

    Result seal(Run run,boolean coverageProved) {
        var runId=run.id();
        if (run.conflict()) return Result.CONFLICT;
        if (!run.exhausted()) return Result.FENCED;
        var pages=jdbc.sql("""
                SELECT count(*), min(sequence), max(sequence), max(digest) FILTER (WHERE sequence=:last)
                FROM broker_sync.import_page WHERE run_id=:run
                """).param("run",runId).param("last",run.checkpoint())
                .query((r,i) -> new PageSet(r.getLong(1),r.getInt(2),r.getInt(3),r.getString(4))).single();
        if (pages.count()!=run.checkpoint() || pages.first()!=1 || pages.last()!=run.checkpoint()
                || !java.util.Objects.equals(pages.tip(),run.lastDigest())) return conflict(runId);
        var digest=ImportDigests.terminalChain(run.context(),coverageProved,run.checkpoint(),run.lastDigest());
        if (run.terminal()!=null) {
            if (run.terminal().equals(digest)) return Result.REPEAT;
            // Legacy manifest may already be committed; never replace its event on an exact retry.
            var legacy=jdbc.sql("SELECT digest FROM broker_sync.import_page WHERE run_id=:run ORDER BY sequence")
                    .param("run",runId).query(String.class).list();
            return run.terminal().equals(ImportDigests.terminal(run.context(),coverageProved,legacy)) ? Result.REPEAT : conflict(runId);
        }
        jdbc.sql("UPDATE broker_sync.import_run SET terminal_digest=:digest WHERE run_id=:run")
                .param("digest",digest).param("run",runId).update();
        append(run,BrokerImportV1.TERMINAL,new BrokerImportV1(1,UUID.randomUUID(),run.account(),runId,run.generation(),runId,
                run.context(),run.mode(),run.checkpoint(),null,digest,List.of(),true,coverageProved,List.of(),run.lastDigest()),1);
        return Result.STORED;
    }

    private record PageSet(long count,int first,int last,String tip) {}

    private void append(Run run,String topic,BrokerImportV1 payload,int seq) {
        long ordered=Math.addExact(Math.multiplyExact(run.generation(),1L << Integer.SIZE),seq);
        var wire=json.writeValueAsString(payload);
        if (wire.getBytes(java.nio.charset.StandardCharsets.UTF_8).length>BrokerImportV1.MAX_WIRE_BYTES) {
            throw new IllegalStateException("Import event exceeds the wire budget");
        }
        outbox.append(new Outbox.Event(payload.eventId(),topic,payload.key(),ordered,wire));
    }

    Result conflict(UUID run) {
        var state=find(run);
        if (jdbc.sql("UPDATE broker_sync.import_run SET conflict=true WHERE run_id=:run AND NOT conflict").param("run",run).update()==1) {
            append(state,BrokerImportV1.CONFLICT,new BrokerImportV1(1,UUID.randomUUID(),state.account(),run,state.generation(),run,
                    state.context(),state.mode(),1,null,ImportDigests.conflict(state.context()),List.of(),false,false,List.of()),1);
        }
        return Result.CONFLICT;
    }

    Run current(UUID runId) {
        var before=find(runId);
        if (before==null || before.generation()!=lockAccount(before.account())) return null;
        return find(runId);
    }

    private long lockAccount(UUID account) {
        return jdbc.sql("SELECT generation FROM broker_sync.import_account WHERE account_id=:account FOR UPDATE")
                .param("account",account).query(Long.class).single();
    }

    private boolean acquisition(UUID run) {
        return jdbc.sql("SELECT EXISTS(SELECT FROM broker_sync.import_acquisition WHERE run_id=:run)")
                .param("run",run).query(Boolean.class).single();
    }

    Run find(UUID run) {
        return jdbc.sql("SELECT run_id,account_id,generation,context_digest,mode,checkpoint,last_digest,exhausted,terminal_digest,conflict FROM broker_sync.import_run WHERE run_id=:run")
                .param("run",run).query((r,i) -> new Run(r.getObject(1,UUID.class),r.getObject(2,UUID.class),r.getLong(3),
                        r.getString(4),r.getString(5),r.getInt(6),r.getString(7),r.getBoolean(8),r.getString(9),r.getBoolean(10))).optional().orElse(null);
    }
}
