package com.mikhail.common.marketdata;

import com.mikhail.common.domain.Currency;
import java.math.BigDecimal;
import java.time.LocalDate;

/** Дневной официальный курс: число рублей за nominal единиц currency, не курс исполнения. */
public record FxRate(Currency currency, LocalDate requestedDate, LocalDate sourceDate, String source,
                     BigDecimal nominal, BigDecimal rubles, String applicability) {
    /** requestedDate is the exact XML_daily date_req, not an interval inferred from ValCurs/@Date. */
    public boolean appliesTo(LocalDate date) {
        return date != null && date.equals(requestedDate) && sourceDate != null && "CBR_XML_DAILY_DATE_REQ".equals(applicability)
                && "cbr".equals(source)
                && currency != null && currency != Currency.RUB
                && nominal != null && nominal.signum() > 0 && nominal.scale() == 0 && nominal.precision() <= 9
                && rubles != null && rubles.signum() > 0 && rubles.scale() >= 0 && rubles.scale() <= 12
                && rubles.precision() <= 24;
    }
}
