package com.mikhail.telegrambot.web;

import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Transition webhooks remain authenticated and validated; neither payload is a payout notification. */
@RestController
@RequestMapping("/api/events")
public class EventController {
    private final com.mikhail.telegrambot.notification.PayoutCandidateInbox payouts;

    public EventController(com.mikhail.telegrambot.notification.PayoutCandidateInbox payouts) { this.payouts=payouts; }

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
}
