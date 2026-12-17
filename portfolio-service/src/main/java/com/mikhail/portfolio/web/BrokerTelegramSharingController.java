package com.mikhail.portfolio.web;

import com.mikhail.portfolio.broker.BrokerConnections;
import com.mikhail.portfolio.security.SessionUser;
import com.mikhail.portfolio.service.TelegramLinkService;
import com.mikhail.portfolio.service.TelegramLinkService.BrokerSharing;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.UUID;
import java.util.function.Supplier;

@RestController
@RequestMapping("/api/broker-connections/{account}/telegram")
public class BrokerTelegramSharingController {
    private final ObjectProvider<BrokerConnections> connections;
    private final TelegramLinkService links;

    public BrokerTelegramSharingController(ObjectProvider<BrokerConnections> connections, TelegramLinkService links) {
        this.connections = connections;
        this.links = links;
    }

    @GetMapping
    ResponseEntity<BrokerSharing> read(@AuthenticationPrincipal SessionUser user, @PathVariable UUID account) {
        return respond(() -> {
            var broker = required();
            UUID selection = broker.sourceSelection(user.userId(), account);
            return selection == null ? null : broker.withSourceSelection(user.userId(), account, selection,
                    () -> links.brokerSharing(user.userId(), account, selection));
        });
    }

    @PutMapping
    ResponseEntity<BrokerSharing> change(@AuthenticationPrincipal SessionUser user, @PathVariable UUID account,
                                         @RequestBody SharingCommand command) {
        if (command.selection() == null || command.bindingVersion() == null || command.enabled() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        return respond(() -> required().withSourceSelection(user.userId(), account, command.selection(),
                () -> links.changeBrokerSharing(user.userId(), account, command.selection(), command.bindingVersion(), command.enabled())));
    }

    private BrokerConnections required() {
        var broker = connections.getIfAvailable();
        if (broker == null) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        return broker;
    }

    private static ResponseEntity<BrokerSharing> respond(Supplier<BrokerSharing> action) {
        try {
            var state = action.get();
            if (state == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(state);
        } catch (ResponseStatusException known) {
            throw known;
        } catch (RuntimeException unavailable) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        }
    }

    record SharingCommand(UUID selection, UUID bindingVersion, Boolean enabled) {}
}
