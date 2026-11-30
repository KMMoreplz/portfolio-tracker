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
