package com.mikhail.portfolio.model;

import java.math.BigDecimal;

public record UserSettings(Long userId, BigDecimal priceAlertThreshold) {
}
