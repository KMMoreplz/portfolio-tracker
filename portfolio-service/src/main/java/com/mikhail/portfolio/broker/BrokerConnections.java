package com.mikhail.portfolio.broker;

import com.mikhail.common.broker.BrokerPeer;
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
        if (scope == null || externalRef == null || externalRef.isBlank()) return null;
        if (authority.active(scope)) return authority.activate(scope, externalRef) ? "ACTIVE" : "REVIEW_REQUIRED";
        var discovered = accounts(owner, session, depositId);
        if (discovered == null || !discovered.contains(externalRef)) return "REVIEW_REQUIRED";
        // Check the actual operations RPC using a separate, bounded read-only preflight grant.
        if (!authority.preflight(scope, externalRef) || !allowed(peer.call("probe", wire(scope).fields(externalRef)))) return "REVIEW_REQUIRED";
        var evidence = authority.reconnecting(scope) ? (continuity.test(scope, externalRef)
                ? BrokerAccountBinding.Evidence.CONTINUITY_CONFIRMED : BrokerAccountBinding.Evidence.UNVERIFIED)
                : BrokerAccountBinding.Evidence.FIRST_BINDING;
        var selected = binding.bind(owner, BrokerAccountBinding.Environment.valueOf(scope.environment()), externalRef,
                scope.accountId(), evidence);
        return selected == BrokerAccountBinding.Result.BOUND && authority.activate(scope, externalRef) ? "ACTIVE" : "REVIEW_REQUIRED";
    }

    public boolean revoke(long owner, UUID account) { return authority.revoke(owner, account); }
    public List<BrokerAuthority.Account> connections(long owner) { return authority.accounts(owner); }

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
                             com.mikhail.portfolio.events.BrokerReconciliation reconciliation) {}

    public ImportView requestOwnerImport(long owner,UUID account,BrokerAcquisition.Query query) {
        if (imports==null || query.from().equals(query.to())) return null;
        var lock=lane(account); lock.lock();
        try {
            long floor=imports.generationFloor(owner,account);
            if (floor<0) return null;
            var command=authority.issue(owner,account,query,floor,run -> imports.ownerRun(owner,account,run)
                    .map(job -> !job.completeScan() && !stopped(job.sourceStep()) && !job.transportConflict()).orElse(true));
            if (command==null || !authority.withinImport(account,command.runId(),command.attempt(),command.digest(),false,
                    () -> imports.registerOwnerJob(command))) return null;
            return ownerImport(owner,account,command.runId());
        } finally { lock.unlock(); }
    }

    public ImportView ownerImport(long owner,UUID account,UUID run) {
        if (imports==null || imports.generationFloor(owner,account)<0) return null;
        var job=imports.ownerRun(owner,account,run).orElse(null);
        if (job==null) return run==null ? new ImportView(null,"idle","idle",null,0,0,0,0,0,0,0,0,false,null) : null;
        var command=authority.currentImport(owner,account,job.runId());
        return importView(job,command,command==null ? null : readProgress(command));
    }

    public ImportView advanceOwnerImport(long owner,UUID account,UUID run) {
        if (imports==null) return null;
        var lock=lane(account);
        if (!lock.tryLock()) return ownerImport(owner,account,run);
        try {
            var job=imports.ownerRun(owner,account,run).orElse(null);
            if (job==null) return null;
            var command=authority.currentImport(owner,account,run);
            if (command==null || job.completeScan() || job.transportConflict() || stopped(job.sourceStep()) || job.waiting())
                return importView(job,command,command==null ? null : readProgress(command));
            if (job.sourceStep().equals("COMPLETE")) {
                int next=job.reviewed()+1;
                if (transferImportEvidence(owner,account,run,next)) {
                    var result=adjudicateImportPage(owner,account,run,next);
                    if (result.isPresent()) imports.ownerReview(run,next,result.orElseThrow());
                }
            } else {
                var step=continueImport(owner,account,run);
                boolean retry=switch (step) {
                    case RETRYABLE_SOURCE, STORAGE_UNCONFIRMED, PEER_UNCONFIRMED, AUTHORITY_UNAVAILABLE -> true;
                    default -> false;
                };
                imports.ownerStep(run,retry && job.retries()>=5 ? "RETRY_BUDGET" : step.name(),retry);
            }
            var progressed=imports.ownerRun(owner,account,run).orElseThrow();
            if (progressed.completeScan()) imports.reconcile(command,progressed);
            return ownerImport(owner,account,run);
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
        return java.util.Set.of("RETRY_BUDGET","DENIED","FENCED","CONFLICT","CURSOR_CYCLE","CURSOR_REJECTED","INVALID_RESPONSE","SOURCE_HTTP").contains(step);
    }

    private record SourceProgress(int staged,long published,long parked) {}
    private SourceProgress readProgress(BrokerAcquisition command) {
        try {
            var p=peer.call("import-progress",command.encode());
            if (p.length!=3) return null;
            return new SourceProgress(Integer.parseInt(p[0]),Long.parseLong(p[1]),Long.parseLong(p[2]));
        } catch (RuntimeException unavailable) { return null; }
    }

    private ImportView importView(BrokerImportInbox.OwnerRun job,BrokerAcquisition command,SourceProgress progress) {
        long parked=progress==null ? 0 : progress.parked();
        boolean denied=command==null;
        boolean stopped=stopped(job.sourceStep()) || job.transportConflict() || parked>0 || denied;
        boolean done=job.completeScan();
        var reason=job.transportConflict() ? "delivery_conflict" : parked>0 ? "delivery_parked" : denied ? "grant_closed"
                : stopped ? job.sourceStep().toLowerCase(java.util.Locale.ROOT)
                : done && job.conflicts()>0 ? "statement_conflict" : done && job.reviewPending()>0 ? "evidence_needed"
                : done ? "coverage_unproved" : job.waiting() ? "retry_backoff" : null;
        var state=done ? "partial" : stopped ? (job.received()>0 || progress!=null && progress.staged()>0 ? "partial" : "failed") : "running";
        var stage=done || stopped ? "closed" : job.sourceStep().equals("COMPLETE") ? "delivery_review" : "acquisition";
        int staged=progress==null ? (int)job.received() : progress.staged();
        var report=imports.savedReconciliation(job.runId()).orElse(null);
        if (done && !stopped && report!=null && !report.reason().equals("application_incomplete")) {
            state=report.status().equals("conflict") ? "partial" : report.status(); reason=report.reason();
        }
        return new ImportView(job.runId(),state,stage,reason,staged,staged,progress==null ? job.received() : progress.published(),
                job.received(),job.observed(),job.applied(),Math.max(0,job.observed()-job.applied()-job.conflicts()),
                job.conflicts()+parked,job.waiting()&&!stopped,report);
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
