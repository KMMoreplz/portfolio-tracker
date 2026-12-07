package com.mikhail.telegrambot.notification;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name="app.events.payout-delivery",havingValue="true")
class PayoutDeliveryScheduler {
    private final PayoutDelivery delivery;
    PayoutDeliveryScheduler(PayoutDelivery delivery) { this.delivery=delivery; }
    @Scheduled(fixedDelayString="${app.events.payout-interval:PT10S}") void tick() { delivery.tick(); }
}
