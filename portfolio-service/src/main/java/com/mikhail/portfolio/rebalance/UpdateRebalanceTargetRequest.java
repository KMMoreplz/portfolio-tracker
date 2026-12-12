package com.mikhail.portfolio.rebalance;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

import java.math.BigDecimal;

/**
 * Запрос на сохранение или обновление целевого правила ребалансировки по счёту.
 */
public record UpdateRebalanceTargetRequest(
        @NotNull(message = "Доля акций обязательна")
        @Min(value = 0, message = "Доля акций должна быть от 0 до 100%")
        @Max(value = 100, message = "Доля акций должна быть от 0 до 100%")
        Integer equityPercent,

        @NotNull(message = "Доля облигаций обязательна")
        @Min(value = 0, message = "Доля облигаций должна быть от 0 до 100%")
        @Max(value = 100, message = "Доля облигаций должна быть от 0 до 100%")
        Integer bondPercent,

        @DecimalMin(value = "0", message = "Порог отклонения не может быть отрицательным")
        @DecimalMax(value = "100", message = "Порог отклонения не может превышать 100 п.п.")
        @Digits(integer = 3, fraction = 2, message = "Порог отклонения поддерживает до 2 знаков после запятой")
        BigDecimal deviationThresholdPp,

        @DecimalMin(value = "0", message = "Минимальная сумма операции не может быть отрицательной")
        @Digits(integer = 16, fraction = 2, message = "Минимальная сумма поддерживает до 2 знаков после запятой")
        BigDecimal minAmountRub
) {
}
