package com.mikhail.portfolio.broker;

import com.mikhail.common.broker.BrokerPeer;
import com.mikhail.common.broker.BrokerPortfolio;
import com.mikhail.common.broker.BrokerAcquisition;
import com.mikhail.common.broker.BrokerEvidenceChunk;
import com.mikhail.portfolio.events.BrokerImportInbox;
import com.mikhail.common.broker.BrokerScope;
import java.net.URI;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.function.BiPredicate;

/** No plaintext bypasses the browser's direct TLS deposit to broker-sync. */
public final class BrokerConnections {
    private static final tools.jackson.databind.json.JsonMapper JSON = tools.jackson.databind.json.JsonMapper.shared();
    private final BrokerAuthority authority;
    private final BrokerDepositPermit permits;
    private final BrokerAccountBinding binding;
    private final BrokerPeer peer;
    private final URI deposit;
    private final BrokerImportInbox imports;
    private final BiPredicate<BrokerDepositPermit.Scope, String> continuity;

    public BrokerConnections(BrokerAuthority authority, BrokerDepositPermit permits, BrokerAccountBinding binding,
                             BrokerPeer peer, URI deposit, BiPredicate<BrokerDepositPermit.Scope, String> continuity) {
        this(authority,permits,binding,peer,deposit,continuity,null);
    }

    public BrokerConnections(BrokerAuthority authority, BrokerDepositPermit permits, BrokerAccountBinding binding, BrokerPeer peer,
                             URI deposit, BiPredicate<BrokerDepositPermit.Scope, String> continuity, BrokerImportInbox imports) {
        if (!"https".equals(deposit.getScheme()) || deposit.getHost() == null || deposit.getUserInfo() != null
                || !"/credential-deposit".equals(deposit.getRawPath()) || deposit.getRawQuery() != null || deposit.getRawFragment() != null) {
            throw new IllegalArgumentException("Expected the dedicated broker HTTPS deposit URL");
        }
        this.authority = authority; this.permits = permits; this.binding = binding; this.peer = peer;
        this.deposit = deposit; this.continuity = continuity; this.imports=imports;
    }

    public Draft begin(long owner, UUID session, String env, UUID account) {
        var scope = authority.begin(owner, session, env, account);
        if (scope == null) return null;
        var issued = permits.issue(owner, session, scope);
        return issued == null ? null : new Draft(scope.depositId(), scope.accountId(), deposit.toASCIIString(), issued.permit(), issued.proof());
    }

    public String[] incoming(String[] request) {
        if (request.length == 0) return denied();
        if (request[0].equals("reserve") && request.length == 3) {
            var scope = permits.reserve(request[1], request[2]);
            // Fail closed on any crash between the independent conditional writes.
            return scope != null && authority.reserve(scope) ? wire(scope).fields() : new String[0];
        }
        if (request[0].equals("permits") && request.length == 10) {
            var scope = fromWire(BrokerScope.parse(request, 1));
            String action = request[7];
            UUID ref = request[8].isEmpty() ? null : UUID.fromString(request[8]);
            var external = request[9].isEmpty() ? null : request[9];
            return decision(authority.permits(action, scope, ref, external)
                    && (!"DEPOSIT".equals(action) || permits.permitsWrite(scope)));
        }
        return denied();
    }

    public String status(long owner, UUID session, UUID depositId) {
        var scope = authority.draft(owner, session, depositId);
        if (scope == null) return null;
        if (authority.active(scope)) return "ACTIVE";
        if (authority.snapshotRef(scope) != null) return "SNAPSHOT_ONLY";
        if (!allowed(peer.call("stored", wire(scope).fields()))) return "AWAITING_DEPOSIT";
        return authority.markStored(scope) ? "STORED" : null;
    }

    public List<String> accounts(long owner, UUID session, UUID depositId) {
        var scope = authority.draft(owner, session, depositId);
        if (scope == null) return null;
        if (!"STORED".equals(status(owner, session, depositId))) return null;
        var response = peer.call("discover", wire(scope).fields());
        return authority.permits("DISCOVER", scope, scope.depositId(), null) ? List.of(response) : null;
    }

    public String select(long owner, UUID session, UUID depositId, String externalRef) {
        var scope = authority.draft(owner, session, depositId);
        if (scope == null || externalRef == null || externalRef.isBlank() || !BrokerSessions.active(session, owner)) return null;
        if (authority.active(scope)) return authority.activeRef(scope, externalRef) ? "ACTIVE" : "REVIEW_REQUIRED";
        var snapshotRef = authority.snapshotRef(scope);
        if (snapshotRef != null) {
            if (!snapshotRef.equals(externalRef)) return "REVIEW_REQUIRED";
            if (!continuity.test(scope, externalRef))
                return externalRef.equals(authority.snapshotRef(scope)) ? "SNAPSHOT_ONLY" : "REVIEW_REQUIRED";
            // Before upgrading this same selection, check that its current credential can still read the account.
            readPortfolio(new BrokerAuthority.PortfolioScope(scope, externalRef));
        } else {
            var discovered = accounts(owner, session, depositId);
            if (discovered == null || !discovered.contains(externalRef)) return "REVIEW_REQUIRED";
            if (!authority.preflight(scope, externalRef) || !allowed(peer.call("probe", wire(scope).fields(externalRef))))
                return "REVIEW_REQUIRED";
        }
        return authority.finishSelection(scope, externalRef, () -> {
            if (!BrokerSessions.active(session, owner)) return "REVIEW_REQUIRED";
            var environment = BrokerAccountBinding.Environment.valueOf(scope.environment());
            var evidence = authority.reconnecting(scope) ? (continuity.test(scope, externalRef)
                    ? BrokerAccountBinding.Evidence.CONTINUITY_CONFIRMED : BrokerAccountBinding.Evidence.UNVERIFIED)
                    : BrokerAccountBinding.Evidence.FIRST_BINDING;
            if (evidence == BrokerAccountBinding.Evidence.UNVERIFIED) {
                return binding.hasLedger(owner, environment, scope.accountId())
                        && (authority.allowSnapshot(scope, externalRef) || externalRef.equals(authority.snapshotRef(scope)))
                        ? "SNAPSHOT_ONLY" : "REVIEW_REQUIRED";
            }
            var selected = binding.bind(owner, environment, externalRef, scope.accountId(), evidence);
            return selected == BrokerAccountBinding.Result.BOUND && authority.activate(scope, externalRef) ? "ACTIVE" : "REVIEW_REQUIRED";
        });
    }

    public boolean revoke(long owner, UUID account) { return authority.revoke(owner, account); }
    public List<BrokerAuthority.Account> connections(long owner) { return authority.accounts(owner); }

    public BrokerPortfolio currentPortfolio(long owner, UUID account) {
        var connection = authority.portfolioScope(owner, account, true);
        return connection == null ? null : readPortfolio(connection);
    }

    public BrokerPortfolio linkedPortfolio(long owner, UUID account, java.util.function.Function<UUID,UUID> chatPermission) {
        var connection = authority.portfolioScope(owner, account, true);
        if (connection==null) return null;
        UUID deposit=connection.scope().depositId();
        UUID permission=chatPermission.apply(deposit);
        if (permission==null) return null;
        var snapshot=readPortfolio(connection);
        return permission.equals(chatPermission.apply(deposit)) && authority.currentSource(connection) ? snapshot : null;
    }

    public UUID sourceSelection(long owner,UUID account) {
        var selected=authority.portfolioScope(owner,account,true);
        return selected==null ? null : selected.scope().depositId();
    }

    /** Снимок выбранного источника и поколения авторизации; null, если доступ уже отозван. */
    public String sourceEpoch(long owner,UUID account) {
        var selected=authority.portfolioScope(owner,account,true);
        if (selected==null) return null;
        var scope=selected.scope();
        return scope.depositId()+"|"+scope.connectionId()+"|"+scope.generation()+"|"+selected.ref();
    }

    public <T> T withSourceSelection(long owner,UUID account,UUID selection,java.util.function.Supplier<T> action) {
        return authority.withinSource(owner,account,selection,null,ignored -> action.get());
    }

    private BrokerPortfolio readPortfolio(BrokerAuthority.PortfolioScope connection) {
        var scope = connection.scope();
        var payload = peer.call("portfolio", wire(scope).fields(connection.ref()));
        if (payload.length == 0 || !authority.permits("PORTFOLIO", scope, scope.depositId(), connection.ref())) {
            throw new IllegalStateException("Current broker portfolio unavailable");
        }
        return java.util.Objects.requireNonNull(JSON.readValue(String.join("", payload), BrokerPortfolio.class));
    }

    public boolean rotate(long owner, UUID account) {
        var scope = authority.activeScope(owner, account);
        return scope != null && allowed(peer.call("rotate", wire(scope).fields()));
    }

    /** This run-registration entry point is not an import publisher. */
    public boolean checkRead(long owner, UUID account) {
        var run = authority.startRead(owner, account);
        return run != null && allowed(peer.call("read-check", wire(run.scope()).fields(run.runId().toString(), run.ref())))
                && authority.permits("READ", run.scope(), run.runId(), run.ref());
    }

    /** Server-side only. The caller must derive owner from the authenticated principal, never from input fields. */
    public UUID startImport(long owner, UUID account, BrokerAcquisition.Query query) {
        if (imports==null) return null;
        long floor=imports.generationFloor(owner,account);
        if (floor<0) return null;
        var command=authority.issueImport(owner,account,query,floor);
        return command==null ? null : command.runId();
    }

    private final java.util.concurrent.locks.ReentrantLock[] ownerLanes=java.util.stream.IntStream.range(0,128)
            .mapToObj(i -> new java.util.concurrent.locks.ReentrantLock()).toArray(java.util.concurrent.locks.ReentrantLock[]::new);
    private java.util.concurrent.locks.ReentrantLock lane(UUID account) { return ownerLanes[Math.floorMod(account.hashCode(),ownerLanes.length)]; }

    public record ImportView(UUID runId,String status,String stage,String reason,int fetched,int staged,long published,
                             long received,long observed,long applied,long pending,long rejected,boolean retryable,
                             com.mikhail.portfolio.events.BrokerReconciliation reconciliation,java.time.OffsetDateTime lastSynchronization,
                             java.time.Instant from,java.time.Instant to) {}

    public ImportView requestOwnerImport(long owner,UUID account,BrokerAcquisition.Query query) {
        return requestOwnerImport(owner,account,query,null);
    }

    public ImportView requestOwnerImport(long owner,UUID account,BrokerAcquisition.Query query,UUID selection) {
        if (imports==null || query.from().equals(query.to())) return null;
        var lock=lane(account); lock.lock();
        try {
            long floor=imports.generationFloor(owner,account);
            if (floor<0) return null;
            var command=authority.issue(owner,account,query,floor,true,selection,run -> imports.ownerRun(owner,account,run)
                    .map(job -> !job.completeScan() && !stopped(job.sourceStep()) && !job.transportConflict()).orElse(true));
            if (command==null || !authority.withinImport(account,command.runId(),command.attempt(),command.digest(),false,
                    () -> imports.registerOwnerJob(command))) return null;
            var selected=authority.portfolioScope(owner,account,true);
            return selected!=null && selected.scope().depositId().equals(command.scope().depositId())
                    ? sourceImport(selected,command.runId()) : null;
        } finally { lock.unlock(); }
    }

    public ImportView ownerImport(long owner,UUID account,UUID run) {
        if (imports==null || imports.generationFloor(owner,account)<0) return null;
        var job=imports.ownerRun(owner,account,run).orElse(null);
        if (job==null) return run==null ? idle() : null;
        var command=authority.currentImport(owner,account,job.runId());
        return importView(job,command,command==null ? null : readProgress(command),false,null);
    }

    public ImportView sourceImport(long owner,UUID account) {
        var selected=authority.portfolioScope(owner,account,true);
        return selected==null ? null : sourceImport(selected,null);
    }

    private ImportView sourceImport(BrokerAuthority.PortfolioScope selected,UUID run) {
        if (imports==null) return null;
        var scope=selected.scope();
        var job=imports.sourceRun(scope.ownerId(),scope.accountId(),run,scope.environment(),selected.ref()).orElse(null);
        if (job==null) return run==null && authority.currentSource(selected) ? idle() : null;
        var command=authority.currentImport(scope.ownerId(),scope.accountId(),job.runId());
        if (command!=null && (!command.sourceOnly() || !command.scope().equals(wire(scope)))) command=null;
        var progress=command==null ? null : readProgress(command);
        var last=imports.lastSynchronization(scope.accountId(),scope.environment(),selected.ref());
        return authority.currentSource(selected) ? importView(job,command,progress,true,last) : null;
    }

    public BrokerImportInbox.ImportedObservations legacyHistory(long owner,UUID account,int offset,int limit) {
        if (imports==null || imports.generationFloor(owner,account)<0) return null;
        return imports.legacyHistory(owner,account,offset,limit);
    }

    private static ImportView idle() {
        return new ImportView(null,"idle","idle",null,0,0,0,0,0,0,0,0,false,null,null,null,null);
    }

    public BrokerImportInbox.ImportedObservations sourceHistory(long owner,UUID account,int offset,int limit) {
        return sourceHistory(owner,account,offset,limit,BrokerImportInbox.HistoryFilter.all());
    }

    public BrokerImportInbox.ImportedObservations sourceHistory(long owner,UUID account,int offset,int limit,
                                                                 BrokerImportInbox.HistoryFilter filter) {
        var selected=authority.portfolioScope(owner,account,true);
        if (imports==null || selected==null) return null;
        var result=imports.sourceHistory(owner,account,selected.scope().environment(),selected.ref(),offset,limit,filter);
        return authority.currentSource(selected) ? result : null;
    }

    public BrokerImportInbox.SourceCalendar sourceCalendar(long owner,UUID account,java.time.YearMonth month) {
        var selected=authority.portfolioScope(owner,account,true);
        if (imports==null || selected==null) return null;
        var result=imports.sourceCalendar(owner,account,selected.scope().environment(),selected.ref(),month);
        return authority.currentSource(selected) ? result : null;
    }

    /**
     * Полные факты выбранного источника и момент последней синхронизации. Разрешение проверяется до и после
     * чтения; при отзыве доступа или смене источника возвращается null, а не устаревшие данные.
     */
    public SourceData sourceData(long owner,UUID account) {
        var selected=authority.portfolioScope(owner,account,true);
        if (imports==null || selected==null) return null;
        var facts=imports.sourceFacts(owner,account,selected.scope().environment(),selected.ref());
        var last=imports.lastSynchronization(selected.scope().accountId(),selected.scope().environment(),selected.ref());
        return authority.currentSource(selected) ? new SourceData(facts,last) : null;
    }

    public record SourceData(List<BrokerImportInbox.SourceFact> facts,java.time.OffsetDateTime synchronizedAt) {}

    public BrokerImportInbox.ImportedObservations importedObservations(long owner,UUID account,UUID run,int offset,int limit) {
        return imports==null ? null : imports.importedObservations(owner,account,run,offset,limit).orElse(null);
    }

    public ImportView advanceOwnerImport(long owner,UUID account,UUID run) {
        var selected=authority.portfolioScope(owner,account,true);
        if (imports==null || selected==null || imports.sourceRun(owner,account,run,selected.scope().environment(),selected.ref()).isEmpty()) return null;
        return advanceImport(owner,account,run,selected);
    }

    private ImportView advanceImport(long owner,UUID account,UUID run,BrokerAuthority.PortfolioScope selected) {
        if (imports==null) return null;
        var lock=lane(account);
        if (!lock.tryLock()) return sourceImport(selected,run);
        try {
            var job=imports.ownerRun(owner,account,run).orElse(null);
            if (job==null) return null;
            var command=authority.currentImport(owner,account,run);
            if (command==null || !command.sourceOnly() || !command.scope().equals(wire(selected.scope()))
                    || job.completeScan() || job.transportConflict() || stopped(job.sourceStep()) || job.waiting()) return sourceImport(selected,run);
            if (job.sourceStep().equals("COMPLETE")) {
                int next=job.reviewed()+1;
                if (transferImportEvidence(owner,account,run,next) && adjudicateImportPage(owner,account,run,next).isPresent()) {
                    imports.ownerStep(run,"COMPLETE",false);
                } else if (job.terminalPages()!=null && job.received()==job.terminalPages()) {
                    // The inbox has the terminal chain; repeated failures now concern evidence, not Kafka lag.
                    imports.ownerStep(run,job.retries()>=5 ? "EVIDENCE_UNAVAILABLE" : "COMPLETE",job.retries()<5);
                }
            } else {
                var step=continueImport(owner,account,run);
                boolean retry=switch (step) {
                    case RETRYABLE_SOURCE, STORAGE_UNCONFIRMED, PEER_UNCONFIRMED, AUTHORITY_UNAVAILABLE -> true;
                    default -> false;
                };
                imports.ownerStep(run,retry && job.retries()>=5 ? "RETRY_BUDGET" : step.name(),retry);
            }
            return sourceImport(selected,run);
        } finally { lock.unlock(); }
    }

    public ImportView reconcileImport(long owner,UUID account,UUID run) {
        if (imports==null) return null;
        var job=imports.ownerRun(owner,account,run).orElse(null);
        if (job==null) return null;
        var command=authority.currentImport(owner,account,run);
        if (command!=null) imports.reconcile(command,job);
        return ownerImport(owner,account,run);
    }

    private static boolean stopped(String step) {
        return java.util.Set.of("RETRY_BUDGET","DENIED","FENCED","CONFLICT","CURSOR_CYCLE","CURSOR_REJECTED","INVALID_RESPONSE",
                "SOURCE_HTTP","EVIDENCE_UNAVAILABLE").contains(step);
    }

    private record SourceProgress(int staged,long published,long parked) {}
    private SourceProgress readProgress(BrokerAcquisition command) {
        try {
            var p=peer.call("import-progress",command.encode());
            if (p.length!=3) return null;
            return new SourceProgress(Integer.parseInt(p[0]),Long.parseLong(p[1]),Long.parseLong(p[2]));
        } catch (RuntimeException unavailable) { return null; }
    }

    private ImportView importView(BrokerImportInbox.OwnerRun job,BrokerAcquisition command,SourceProgress progress,
                                  boolean source,java.time.OffsetDateTime lastSynchronization) {
        long parked=progress==null ? 0 : progress.parked();
        boolean denied=command==null;
        boolean stopped=stopped(job.sourceStep()) || job.transportConflict() || parked>0 || denied || source && job.conflicts()>0;
        boolean done=job.completeScan();
        boolean sourceSuccess=source && done && !stopped;
        var reason=sourceSuccess ? null : job.transportConflict() ? "delivery_conflict" : parked>0 ? "delivery_parked" : denied ? "grant_closed"
                : stopped ? job.sourceStep().toLowerCase(java.util.Locale.ROOT)
                : done && job.conflicts()>0 ? "statement_conflict" : done && job.reviewPending()>0 ? "evidence_needed"
                : done ? "coverage_unproved" : job.waiting() ? "retry_backoff" : null;
        var state=sourceSuccess ? "success" : done ? "partial" : stopped ? (job.received()>0 || progress!=null && progress.staged()>0 ? "partial" : "failed") : "running";
        var stage=done || stopped ? "closed" : job.sourceStep().equals("COMPLETE") ? "delivery_review" : "acquisition";
        int staged=progress==null ? (int)job.received() : progress.staged();
        var report=source ? null : imports.savedReconciliation(job.runId()).orElse(null);
        if (!source && done && !stopped && report!=null && !report.reason().equals("application_incomplete")) {
            state=report.status().equals("conflict") ? "partial" : report.status(); reason=report.reason();
        }
        return new ImportView(job.runId(),state,stage,reason,staged,staged,progress==null ? job.received() : progress.published(),
                job.received(),job.observed(),job.applied(),Math.max(0,job.observed()-job.applied()-job.conflicts()),
                job.conflicts()+parked,job.waiting()&&!stopped,report,lastSynchronization,
                command==null ? null : command.query().from(),command==null ? null : command.query().to());
    }

    /** Re-authorize the same command, including after a lost peer response. Never allocate a replacement implicitly. */
    public BrokerAcquisition.Step continueImport(long owner, UUID account, UUID run) {
        if (imports==null) return BrokerAcquisition.Step.DENIED;
        try {
            var command=authority.currentImport(owner,account,run);
            if (command==null || !authority.withinImport(account,run,command.attempt(),command.digest(),false,
                    () -> imports.authorizeAcquisition(command))) return BrokerAcquisition.Step.DENIED;
            final String[] answer;
            try { answer=peer.call("import-page",command.encode()); }
            catch (RuntimeException lost) { return BrokerAcquisition.Step.PEER_UNCONFIRMED; }
            if (!authority.permits("IMPORT",fromWire(command.scope()),run,command.digest())) return BrokerAcquisition.Step.DENIED;
            return answer.length==1 ? BrokerAcquisition.Step.valueOf(answer[0]) : BrokerAcquisition.Step.PEER_UNCONFIRMED;
        } catch (RuntimeException unavailable) { return BrokerAcquisition.Step.AUTHORITY_UNAVAILABLE; }
    }

    /** Trusted server entry only; there is no public raw-data or terminal-to-posting shortcut. */
    public boolean transferImportEvidence(long owner,UUID account,UUID run,int sequence) {
        if (imports==null || sequence<1) return false;
        try {
            var command=authority.currentImport(owner,account,run);
            if (command==null) return false;
            var transferred=imports.transferEvidence(command,sequence,id -> evidence(command,sequence,id));
            return transferred && authority.permits("IMPORT",fromWire(command.scope()),run,command.digest());
        } catch (RuntimeException unavailable) { return false; }
    }

    public java.util.Optional<BrokerImportInbox.PageReview> adjudicateImportPage(long owner,UUID account,UUID run,int sequence) {
        if (imports==null || sequence<1) return java.util.Optional.empty();
        var command=authority.currentImport(owner,account,run);
        return command==null ? java.util.Optional.empty() : imports.adjudicate(command,sequence);
    }

    private byte[] evidence(BrokerAcquisition command,int sequence,UUID id) {
        var result=new java.io.ByteArrayOutputStream();
        int total=-1;
        for (int offset=0;total<0 || offset<total;offset+=BrokerEvidenceChunk.BYTES) {
            var response=peer.call("import-evidence",command.encode(),Integer.toString(sequence),id.toString(),Integer.toString(offset));
            if (response.length!=2) return null;
            int size=Integer.parseInt(response[0]);
            if (size<1 || size>BrokerEvidenceChunk.MAX_ITEM_BYTES || total>=0 && total!=size) return null;
            total=size;
            var next=java.util.Base64.getDecoder().decode(response[1]);
            if (next.length!=Math.min(BrokerEvidenceChunk.BYTES,total-offset)) return null;
            result.writeBytes(next);
        }
        return result.toByteArray();
    }

    private static String[] denied() { return decision(false); }
    private static String[] decision(boolean allow) { return new String[]{allow ? "ALLOW" : "DENY"}; }
    private static boolean allowed(String[] result) { return Arrays.equals(result, decision(true)); }
    static BrokerScope wire(BrokerDepositPermit.Scope s) { return new BrokerScope(s.depositId(), s.connectionId(), s.ownerId(),
            s.accountId(), s.environment(), s.generation()); }
    static BrokerDepositPermit.Scope fromWire(BrokerScope s) { return new BrokerDepositPermit.Scope(s.depositId(), s.connectionId(),
            s.ownerId(), s.accountId(), s.environment(), s.generation()); }

    public record Draft(UUID depositId, UUID accountId, String endpoint, String permit, String proof) {
        @Override public String toString() { return "BrokerDepositDraft"; }
    }
}
