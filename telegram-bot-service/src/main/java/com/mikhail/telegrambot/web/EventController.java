package com.mikhail.telegrambot.web;

import com.mikhail.telegrambot.bot.TelegramApiGateway;
import com.mikhail.telegrambot.bot.TelegramGateway;
import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Transition webhooks remain authenticated and validated; neither payload is a payout notification. */
@RestController
@RequestMapping("/api/events")
public class EventController {
    private final com.mikhail.telegrambot.notification.PayoutCandidateInbox payouts;
    private final TelegramGateway telegramGateway;
    private final String configuredUsername;

    @Autowired
    public EventController(com.mikhail.telegrambot.notification.PayoutCandidateInbox payouts,
                           TelegramGateway telegramGateway,
                           @Value("${telegram.bot-username:}") String configuredUsername) {
        this.payouts = payouts;
        this.telegramGateway = telegramGateway;
        this.configuredUsername = TelegramApiGateway.normalizeUsername(configuredUsername);
    }

    public EventController(com.mikhail.telegrambot.notification.PayoutCandidateInbox payouts) {
        this(payouts, null, "");
    }

    @GetMapping("/bot-info")
    public BotInfoDto botInfo() {
        String username = configuredUsername != null
                ? configuredUsername
                : (telegramGateway == null ? null : telegramGateway.botUsername().orElse(null));
        return new BotInfoDto(username);
    }

    @PostMapping("/payout")
    public ResponseEntity<DeliveryResultDto> receivePayout(@RequestBody com.mikhail.common.events.PayoutCandidateV1 candidate) {
        return payouts.accept(candidate)==com.mikhail.events.KafkaInboxPoller.Disposition.APPLIED
                ? acceptedWithoutDelivery() : ResponseEntity.status(422).build();
    }
    @PostMapping
    public ResponseEntity<DeliveryResultDto> receive(@Valid @RequestBody EventRequestDto dto) {
        return acceptedWithoutDelivery();
    }

    @PostMapping("/price")
    public ResponseEntity<DeliveryResultDto> receivePrice(@Valid @RequestBody PriceEventRequestDto dto) {
        return acceptedWithoutDelivery();
    }

    private ResponseEntity<DeliveryResultDto> acceptedWithoutDelivery() {
        return ResponseEntity.accepted().body(new DeliveryResultDto(0));
    }

    public record DeliveryResultDto(int delivered) {}
    public record BotInfoDto(String username) {}
}
