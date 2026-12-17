package com.mikhail.portfolio.web;

import com.mikhail.common.broker.BrokerPortfolio;
import com.mikhail.portfolio.broker.BrokerConnections;
import com.mikhail.portfolio.service.TelegramLinkService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
public class TelegramBrokerPortfolioController {
    private final TelegramLinkService links;
    private final ObjectProvider<BrokerConnections> connections;

    public TelegramBrokerPortfolioController(TelegramLinkService links, ObjectProvider<BrokerConnections> connections) {
        this.links = links;
        this.connections = connections;
    }

    @GetMapping("/api/telegram/ledger-accounts/{accountId}/broker-portfolio")
    ResponseEntity<BrokerPortfolio> portfolio(@RequestHeader("X-Telegram-Chat-Id") long chatId,
            @RequestHeader("X-Telegram-Grant") String token, @PathVariable UUID accountId) {
        long owner = links.requireGrant(chatId, token).getId();
        BrokerPortfolio snapshot;
        try {
            var service = connections.getIfAvailable();
            snapshot = service == null ? null : service.linkedPortfolio(owner, accountId,
                    deposit -> links.brokerShareVersion(owner,chatId,token,accountId,deposit));
        } catch (RuntimeException unavailable) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).cacheControl(CacheControl.noStore()).build();
        }
        if (links.requireGrant(chatId, token).getId() != owner) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).cacheControl(CacheControl.noStore()).build();
        }
        if (snapshot == null) return ResponseEntity.status(HttpStatus.NOT_FOUND).cacheControl(CacheControl.noStore()).build();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(snapshot);
    }
}
