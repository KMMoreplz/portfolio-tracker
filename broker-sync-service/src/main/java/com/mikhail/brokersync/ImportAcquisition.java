package com.mikhail.brokersync;

import com.mikhail.brokersync.credentials.BrokerCredentialVault;
import com.mikhail.brokersync.tinvest.TInvestOperationsClient;
import com.mikhail.common.broker.BrokerAcquisition;
import com.mikhail.common.broker.BrokerAcquisition.Step;
import com.mikhail.common.broker.BrokerEvidenceChunk;
import com.mikhail.common.events.BrokerImportV1;
import com.mikhail.events.Inbox;
import com.mikhail.events.Outbox;
import com.mikhail.events.PollingRelay.Publication;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** A call performs at most one source exchange and one durable page transition. No lock is held over source IO. */
@Service
public class ImportAcquisition {
    private final ImportStaging staging;
    private final JdbcClient jdbc;
    private final TransactionTemplate tx;

    public ImportAcquisition(ImportStaging staging, JdbcClient jdbc, TransactionTemplate tx) {
        this.staging=staging; this.jdbc=jdbc; this.tx=tx;
    }

    public Step advance(BrokerAcquisition command, BrokerCredentialVault vault, TInvestOperationsClient client) {
        if (!command.scope().environment().equals(client.environment().name())) return Step.DENIED;
        Runnable authority = () -> vault.requireImport(command);
        try {
            authority.run();
            var position=Objects.requireNonNull(tx.execute(status -> prepare(command,authority)));
            if (position.outcome()!=null) return position.outcome();
            try {
                var page=vault.readImportPage(command,position.cursor(),client);
                authority.run();
                if (page.operations().size() > command.query().limit()
                        || page.operations().size() > BrokerImportV1.MAX_OBSERVATIONS) {
                    return stop(command,position,Step.INVALID_RESPONSE,authority);
                }
                return tx.execute(status -> commit(command,position,page,authority));
            } catch (TInvestOperationsClient.ReadFailure failure) {
                authority.run();
                return switch (failure.kind()) {
                    case CURSOR_REJECTED -> stop(command,position,Step.CURSOR_REJECTED,authority);
                    case INVALID_RESPONSE -> stop(command,position,Step.INVALID_RESPONSE,authority);
                    case HTTP_STATUS -> failure.httpStatus()==429 || failure.httpStatus()>=500 ? Step.RETRYABLE_SOURCE
                            : stop(command,position,Step.SOURCE_HTTP,authority);
                    default -> Step.RETRYABLE_SOURCE;
                };
            }
        } catch (BrokerCredentialVault.VaultFailure failure) {
            return switch (failure.code()) {
                case DENIED -> Step.DENIED;
                case AUTHORITY_UNAVAILABLE -> Step.AUTHORITY_UNAVAILABLE;
                case STORAGE_UNAVAILABLE -> Step.STORAGE_UNCONFIRMED;
                default -> Step.RETRYABLE_SOURCE;
            };
        } catch (DataAccessException | TransactionException unconfirmed) {
            // Commit may already have succeeded. The next invocation reads the persisted position before issuing any RPC.
            return Step.STORAGE_UNCONFIRMED;
        }
    }

    private Position prepare(BrokerAcquisition command, Runnable authority) {
        var runId=command.runId();
        var started=staging.start(command.scope().accountId(),runId,command.attempt(),command.digest(),BrokerAcquisition.MODE);
        if (started==ImportStaging.Result.FENCED) return Position.closed(Step.FENCED);
        if (started==ImportStaging.Result.CONFLICT) return Position.closed(Step.CONFLICT);
        var run=staging.current(runId);
        if (run==null) return Position.closed(Step.FENCED);
        if (started==ImportStaging.Result.STORED) {
            // Parked E4 envelopes normally block their key. A separately authorized new acquisition may close
            // only its own superseded acquisition predecessors, without pretending they were published.
            jdbc.sql("""
                    UPDATE broker_sync.outbox o SET suppressed_at=statement_timestamp()
                     FROM broker_sync.import_run old JOIN broker_sync.import_acquisition x USING (run_id)
                    WHERE old.account_id=:account AND old.generation<:attempt AND o.partition_key=:key
                      AND o.aggregate_sequence / 4294967296=old.generation AND o.published_at IS NULL AND o.suppressed_at IS NULL
                    """).param("account",run.account()).param("attempt",run.generation())
                    .param("key",run.account().toString()).update();
            jdbc.sql("INSERT INTO broker_sync.import_acquisition(run_id,command) VALUES(:run,:command)")
                    .param("run",runId).param("command",command.encode()).update();
        } else if (!command.encode().equals(savedCommand(runId))) return Position.closed(Step.CONFLICT);
        authority.run();
        return position(run);
    }

    private Position position(ImportStaging.Run run) {
        if (run.conflict()) return Position.closed(Step.CONFLICT);
        if (run.terminal()!=null) return Position.closed(Step.COMPLETE);
        var stopped=jdbc.sql("SELECT stopped FROM broker_sync.import_acquisition WHERE run_id=:run")
                .param("run",run.id()).query(String.class).optional().orElse(null);
        if (stopped!=null) return Position.closed(Step.valueOf(stopped));
        var next=run.checkpoint()==0 ? null : jdbc.sql("""
                SELECT next_cursor FROM broker_sync.import_acquired_page WHERE run_id=:run AND sequence=:seq
                """).param("run",run.id()).param("seq",run.checkpoint()).query(byte[].class).single();
        if ((run.checkpoint()!=0 && next==null) || run.exhausted()) throw new IllegalStateException("Inconsistent acquisition checkpoint");
        return new Position(run.checkpoint(),run.lastDigest(),next==null ? null : new String(next,StandardCharsets.UTF_8),null);
    }

    private Step commit(BrokerAcquisition command, Position expected, TInvestOperationsClient.SourcePage page, Runnable authority) {
        var run=staging.current(command.runId());
        if (run==null) return Step.FENCED;
        authority.run();
        if (run.conflict()) return Step.CONFLICT;
        var raw=page.raw();
        int seq=Math.incrementExact(expected.checkpoint());
        if (run.checkpoint()>=seq) {
            var saved=jdbc.sql("SELECT raw_page FROM broker_sync.import_acquired_page WHERE run_id=:run AND sequence=:seq")
                    .param("run",run.id()).param("seq",seq).query(byte[].class).single();
            if (!Arrays.equals(saved,raw)) {
                staging.conflict(run.id());
                authority.run();
                return Step.CONFLICT;
            }
            return Step.ALREADY_ADVANCED;
        }
        var actual=position(run);
        if (!actual.equals(expected)) return actual.outcome()==null ? Step.FENCED : actual.outcome();
        String next=page.nextCursor();
        var digest=next==null ? null : Inbox.hash(next);
        if (digest!=null && jdbc.sql("""
                SELECT EXISTS(SELECT FROM broker_sync.import_acquired_page WHERE run_id=:run AND next_cursor_digest=:digest)
                """).param("run",run.id()).param("digest",digest).query(Boolean.class).single()) {
            return markStopped(run.id(),Step.CURSOR_CYCLE,authority);
        }
        List<ImportStaging.Raw> records=new ArrayList<>(page.operations().size());
        for (var operation:page.operations()) {
            records.add(new ImportStaging.Raw(UUID.randomUUID(),operation.evidence()));
        }
        if (staging.stage(run,seq,expected.digest(),page.last(),records,true)!=ImportStaging.Result.STORED) {
            throw new IllegalStateException("Current acquisition did not stage its next page");
        }
        jdbc.sql("""
                INSERT INTO broker_sync.import_acquired_page(run_id,sequence,next_cursor,next_cursor_digest,raw_page)
                VALUES (:run,:seq,:next,:digest,:raw)
                """).param("run",run.id()).param("seq",seq).param("next",next==null ? null : next.getBytes(StandardCharsets.UTF_8),java.sql.Types.BINARY)
                .param("digest",digest).param("raw",raw).update();
        if (page.last() && staging.seal(staging.find(run.id()),false)!=ImportStaging.Result.STORED) {
            throw new IllegalStateException("Current acquisition did not seal its terminal");
        }
        authority.run(); // Last check inside the page/terminal transaction; a denial rolls everything back.
        return page.last() ? Step.COMPLETE : Step.ADVANCED;
    }

    private Step stop(BrokerAcquisition command, Position expected, Step cause, Runnable authority) {
        return tx.execute(status -> {
            var run=staging.current(command.runId());
            if (run==null) return Step.FENCED;
            authority.run();
            var actual=position(run);
            if (!actual.equals(expected)) return actual.outcome()==null ? Step.ALREADY_ADVANCED : actual.outcome();
            return markStopped(run.id(),cause,authority);
        });
    }

    private Step markStopped(UUID run, Step cause, Runnable authority) {
        jdbc.sql("UPDATE broker_sync.import_acquisition SET stopped=:cause WHERE run_id=:run AND stopped IS NULL")
                .param("run",run).param("cause",cause.name()).update();
        authority.run();
        return cause;
    }

    private String savedCommand(UUID run) {
        return jdbc.sql("SELECT command FROM broker_sync.import_acquisition WHERE run_id=:run")
                .param("run",run).query(String.class).optional().orElse(null);
    }

    public String[] progress(BrokerAcquisition command,BrokerCredentialVault vault) {
        vault.requireImport(command);
        var progress=new ImportDeliveryProgress(jdbc).load(command.runId());
        vault.requireImport(command);
        if (progress.isEmpty() || progress.orElseThrow().superseded()) return new String[]{"DENY"};
        var p=progress.orElseThrow();
        return new String[]{Integer.toString(p.stagedPages()),Long.toString(p.published()),Long.toString(p.parked())};
    }

    /** Narrow lookup: only one delivered observation and one bounded chunk; no cursor, query or credential leaves this path. */
    public String[] evidence(BrokerAcquisition command, int sequence, UUID observation, int offset, BrokerCredentialVault vault) {
        if (sequence<1 || offset<0 || offset>=BrokerEvidenceChunk.MAX_ITEM_BYTES || offset%BrokerEvidenceChunk.BYTES!=0) return new String[]{"DENY"};
        vault.requireImport(command);
        var chunk=jdbc.sql("""
                SELECT octet_length(convert_to(o.raw_evidence,'UTF8')), substring(convert_to(o.raw_evidence,'UTF8') FROM :start FOR :size)
                FROM broker_sync.raw_observation o JOIN broker_sync.import_acquisition x USING (run_id)
                JOIN broker_sync.import_run r USING (run_id) JOIN broker_sync.import_account a USING (account_id)
                WHERE r.run_id=:run AND r.account_id=:account AND r.generation=:attempt AND a.generation=r.generation
                  AND NOT r.conflict AND x.command=:binding AND o.sequence=:sequence AND o.observation_id=:observation
                """).param("start",offset+1).param("size",BrokerEvidenceChunk.BYTES).param("run",command.runId())
                .param("account",command.scope().accountId()).param("attempt",command.attempt()).param("binding",command.encode())
                .param("sequence",sequence).param("observation",observation)
                .query((row, i) -> new String[]{Integer.toString(row.getInt(1)),java.util.Base64.getEncoder().encodeToString(row.getBytes(2))})
                .optional();
        vault.requireImport(command);
        return chunk.orElseGet(() -> new String[]{"DENY"});
    }

    /** Read no raw page/cursor. Legacy rows deliberately do not need a connector grant. */
    public Publication publication(Outbox.Event event, java.util.function.Consumer<BrokerAcquisition> credentials) {
        var target=jdbc.sql("""
                SELECT x.command,a.generation=r.generation FROM broker_sync.import_run r
                JOIN broker_sync.import_acquisition x USING (run_id) JOIN broker_sync.import_account a USING (account_id)
                WHERE r.account_id::text=:key AND r.generation=:generation
                """).param("key",event.key()).param("generation",event.sequence() >>> Integer.SIZE)
                .query((r,i) -> new PublicationTarget(r.getString(1),r.getBoolean(2))).optional();
        if (target.isEmpty()) return Publication.ALLOW;
        if (credentials==null) return Publication.RETRY;
        if (!target.get().current()) return Publication.SUPPRESS;
        try {
            credentials.accept(BrokerAcquisition.decode(target.get().command()));
            return Publication.ALLOW;
        } catch (BrokerCredentialVault.VaultFailure denied) {
            return denied.code()==BrokerCredentialVault.Code.DENIED ? Publication.SUPPRESS : Publication.RETRY;
        }
    }

    private record PublicationTarget(String command,boolean current) { @Override public String toString() { return "ImportPublication"; } }
    private record Position(int checkpoint,String digest,String cursor,Step outcome) {
        static Position closed(Step step) { return new Position(-1,null,null,step); }
        @Override public String toString() { return "ImportCheckpoint"; }
    }
}
