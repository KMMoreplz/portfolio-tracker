package com.mikhail.portfolio.broker;

import com.mikhail.common.broker.BrokerPortfolio;
import com.mikhail.portfolio.security.SessionUser;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

@RestController
@RequestMapping("/api/broker-connections")
public class BrokerConnectionsController {
    private final ObjectProvider<BrokerConnections> provider;
    public BrokerConnectionsController(ObjectProvider<BrokerConnections> provider) { this.provider = provider; }

    @GetMapping("/status") ResponseEntity<Map<String, Boolean>> status() {
        return safe(Map.of("enabled", provider.getIfAvailable() != null));
    }

    @GetMapping ResponseEntity<List<BrokerAuthority.Account>> list(@AuthenticationPrincipal SessionUser user) {
        return safe(attempt(() -> required().connections(user.userId())));
    }

    @PostMapping("/drafts") ResponseEntity<BrokerConnections.Draft> begin(@AuthenticationPrincipal SessionUser user,
            HttpServletRequest request, @RequestBody Start input) {
        var connections = required();
        if (!"SANDBOX".equals(input.environment()) && !"PRODUCTION".equals(input.environment())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        var session = BrokerSessions.bind(request, user.userId());
        return safe(found(attempt(() -> connections.begin(user.userId(), session, input.environment(), input.accountId()))));
    }

    @GetMapping("/drafts/{id}") ResponseEntity<Map<String, String>> draft(@AuthenticationPrincipal SessionUser user,
            HttpServletRequest request, @PathVariable UUID id) {
        return safe(Map.of("state", found(attempt(() -> required().status(user.userId(), session(request), id)))));
    }

    @PostMapping("/drafts/{id}/accounts") ResponseEntity<List<String>> accounts(@AuthenticationPrincipal SessionUser user,
            HttpServletRequest request, @PathVariable UUID id) {
        return safe(found(attempt(() -> required().accounts(user.userId(), session(request), id))));
    }

    @PostMapping("/drafts/{id}/choose") ResponseEntity<Map<String, String>> choose(@AuthenticationPrincipal SessionUser user,
            HttpServletRequest request, @PathVariable UUID id, @RequestBody Choose input) {
        return safe(Map.of("state", found(attempt(() -> required().select(user.userId(), session(request), id, input.externalRef())))));
    }

    @DeleteMapping("/{account}") ResponseEntity<Void> revoke(@AuthenticationPrincipal SessionUser user, @PathVariable UUID account) {
        if (!attempt(() -> required().revoke(user.userId(), account))) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    @PostMapping("/{account}/read-check") ResponseEntity<Void> read(@AuthenticationPrincipal SessionUser user, @PathVariable UUID account) {
        if (!attempt(() -> required().checkRead(user.userId(), account))) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    @PostMapping("/{account}/rotate-key") ResponseEntity<Void> rotate(@AuthenticationPrincipal SessionUser user, @PathVariable UUID account) {
        if (!attempt(() -> required().rotate(user.userId(), account))) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    @GetMapping("/{account}/portfolio") ResponseEntity<BrokerPortfolio> portfolio(@AuthenticationPrincipal SessionUser user,
            @PathVariable UUID account) {
        return safe(found(attempt(() -> required().currentPortfolio(user.userId(), account))));
    }

    @GetMapping("/{account}/imports") ResponseEntity<BrokerConnections.ImportView> importStatus(@AuthenticationPrincipal SessionUser user,
            @PathVariable UUID account) {
        return safe(found(attempt(() -> required().sourceImport(user.userId(),account))));
    }

    @GetMapping("/{account}/legacy-history") ResponseEntity<com.mikhail.portfolio.events.BrokerImportInbox.ImportedObservations> legacyHistory(
            @AuthenticationPrincipal SessionUser user,@PathVariable UUID account,@RequestParam(defaultValue="0") int offset,
            @RequestParam(defaultValue="25") int limit) {
        requirePage(offset,limit);
        return safe(found(attempt(() -> required().legacyHistory(user.userId(),account,offset,limit))));
    }

    @GetMapping("/{account}/history") ResponseEntity<?> sourceHistory(
            @AuthenticationPrincipal SessionUser user,@PathVariable UUID account,@RequestParam(defaultValue="0") int offset,
            @RequestParam(defaultValue="25") int limit,@RequestParam(required=false) String from,
            @RequestParam(required=false) String to,@RequestParam(required=false) String type,
            @RequestParam(required=false) String instrument,@RequestParam(required=false) String status,
            @RequestParam(required=false) String month,@RequestParam(required=false) Boolean calendar,
            @RequestParam(required=false) UUID operationId) {
        if (month != null || Boolean.TRUE.equals(calendar)) return sourceCalendar(user, account, month);
        requirePage(offset,limit);
        var filter=historyFilter(from,to,type,instrument,status,operationId);
        return safe(found(attempt(() -> required().sourceHistory(user.userId(),account,offset,limit,filter))));
    }

    private ResponseEntity<com.mikhail.portfolio.events.BrokerImportInbox.SourceCalendar> sourceCalendar(
            @AuthenticationPrincipal SessionUser user,@PathVariable UUID account,String month) {
        java.time.YearMonth selected=null;
        try { if (month!=null && !month.isBlank()) selected=java.time.YearMonth.parse(month); }
        catch (RuntimeException invalid) { throw new ResponseStatusException(HttpStatus.BAD_REQUEST); }
        var requested=selected;
        return safe(found(attempt(() -> required().sourceCalendar(user.userId(),account,requested))));
    }

    private static com.mikhail.portfolio.events.BrokerImportInbox.HistoryFilter historyFilter(
            String from,String to,String type,String instrument,String status,UUID operationId) {
        try {
            var zone=com.mikhail.common.marketdata.MarketCalendar.MOSCOW;
            var start=from==null || from.isBlank() ? null : java.time.LocalDate.parse(from).atStartOfDay(zone).toInstant();
            var end=to==null || to.isBlank() ? null : java.time.LocalDate.parse(to).plusDays(1).atStartOfDay(zone).toInstant();
            if (start!=null && end!=null && !start.isBefore(end) || type!=null && !type.matches("[A-Z0-9_]{1,100}")
                    || status!=null && !status.matches("[A-Z0-9_]{1,100}")
                    || instrument!=null && (instrument.isBlank() || instrument.length()>128)) throw new IllegalArgumentException();
            return new com.mikhail.portfolio.events.BrokerImportInbox.HistoryFilter(start,end,
                    type==null || type.isBlank() ? null : type,instrument==null || instrument.isBlank() ? null : instrument.trim(),
                    status==null || status.isBlank() ? null : status,operationId);
        } catch (RuntimeException invalid) { throw new ResponseStatusException(HttpStatus.BAD_REQUEST); }
    }

    @PostMapping("/{account}/imports") ResponseEntity<BrokerConnections.ImportView> startImport(@AuthenticationPrincipal SessionUser user,
            @PathVariable UUID account,@RequestBody ImportStart request) {
        final com.mikhail.common.broker.BrokerAcquisition.Query query;
        try {
            var from=java.time.Instant.parse(request.from()); var to=java.time.Instant.parse(request.to());
            if (!from.isBefore(to)) throw new IllegalArgumentException();
            query=new com.mikhail.common.broker.BrokerAcquisition.Query(from,to,100,null,null,null,false,false,false);
        } catch (RuntimeException invalid) { throw new ResponseStatusException(HttpStatus.BAD_REQUEST); }
        return safe(found(attempt(() -> required().requestOwnerImport(user.userId(),account,query,request.selection()))));
    }

    @PostMapping("/{account}/imports/{run}/advance") ResponseEntity<BrokerConnections.ImportView> advanceImport(@AuthenticationPrincipal SessionUser user,
            @PathVariable UUID account,@PathVariable UUID run) {
        return safe(found(attempt(() -> required().advanceOwnerImport(user.userId(),account,run))));
    }


    @GetMapping("/{account}/imports/{run}/observations")
    ResponseEntity<com.mikhail.portfolio.events.BrokerImportInbox.ImportedObservations> observations(@AuthenticationPrincipal SessionUser user,
            @PathVariable UUID account, @PathVariable UUID run, @RequestParam(defaultValue="0") int offset,
            @RequestParam(defaultValue="25") int limit) {
        requirePage(offset,limit);
        return safe(found(attempt(() -> required().importedObservations(user.userId(),account,run,offset,limit))));
    }

    private static void requirePage(int offset,int limit) {
        if (offset<0 || limit<1 || limit>100) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
    }

    private BrokerConnections required() {
        var operations = provider.getIfAvailable();
        if (operations == null) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        return operations;
    }
    private static UUID session(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (session == null || !(session.getAttribute(BrokerSessions.KEY) instanceof BrokerSessions.Binding bound)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        return bound.ref();
    }
    private static <T> T found(T value) {
        if (value == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return value;
    }
    private static <T> T attempt(Supplier<T> command) {
        try { return command.get(); }
        catch (ResponseStatusException denied) { throw denied; }
        catch (RuntimeException unavailable) { throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE); }
    }
    private static <T> ResponseEntity<T> safe(T value) { return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(value); }
    record ImportStart(String from,String to,UUID selection) {}
    record Start(String environment, UUID accountId) {}
    record Choose(String externalRef) {}
}
