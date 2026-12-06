package com.mikhail.portfolio.service;

import com.mikhail.common.domain.Currency;
import com.mikhail.common.domain.Transaction;
import com.mikhail.common.domain.TransactionType;
import com.mikhail.common.marketdata.FxRate;
import com.mikhail.portfolio.marketdata.MarketDataClient;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class ValuationEvidenceTest {
    @Test void oldPurchaseSurvivesBatchBoundary() {
        var market = mock(MarketDataClient.class);
        when(market.isConfigured()).thenReturn(true);
        LocalDate start = LocalDate.of(2020,1,1);
        var dates = Set.copyOf(start.datesUntil(start.plusDays(367)).toList());
        when(market.exchangeRates(anySet(), anySet())).thenAnswer(call -> {
            Set<LocalDate> batch = call.getArgument(0);
            assertThat(batch.size()).isLessThanOrEqualTo(366);
            return batch.stream().map(day -> new FxRate(Currency.USD, day, day, "cbr", BigDecimal.ONE, BigDecimal.TEN,"CBR_XML_DAILY_DATE_REQ")).toList();
        });
        var book = new ExchangeRateProvider(market, Optional.empty()).load(dates, Set.of(Currency.USD), Currency.RUB);
        assertThat(book.convert(BigDecimal.ONE, Currency.USD, Currency.RUB, start)).isEqualByComparingTo("10");
    }

    @Test void simultaneousTradesHaveQuantityButNoOrderDependentBasis() {
        var date = OffsetDateTime.parse("2020-01-01T10:00:00Z");
        var initial = trade(1L, TransactionType.BUY, "10", date.minusDays(1));
        var rates = new ExchangeRateProvider(mock(MarketDataClient.class), Optional.empty())
                .load(Set.of(), Set.of(Currency.USD), Currency.USD);
        for (boolean reverse : List.of(false,true)) {
            var buy = trade(reverse ? 3L : 2L, TransactionType.BUY, "30", date);
            var sell = trade(reverse ? 2L : 3L, TransactionType.SELL, "20", date);
            var ops = LegacyPositionBasis.sorted(List.of(sell, buy, initial), date.toLocalDate());
            var result = LegacyPositionBasis.replay(ops, Currency.USD, rates).get("ABC");
            assertThat(result.quantity).isEqualByComparingTo("1");
            assertThat(result.baseCost).isNull();
        }
    }

    @Test void simultaneousTradesWithIdenticalUnitBasisKeepTheIndependentCost() {
        var date = OffsetDateTime.parse("2020-01-01T10:00:00Z");
        var rates = new ExchangeRateProvider(mock(MarketDataClient.class), Optional.empty())
                .load(Set.of(),Set.of(Currency.USD),Currency.USD);
        var ops = List.of(trade(1,TransactionType.BUY,"10",date.minusDays(1)),
                trade(2,TransactionType.BUY,"10",date),trade(3,TransactionType.SELL,"20",date));
        assertThat(LegacyPositionBasis.replay(ops,Currency.USD,rates).get("ABC").baseCost).isEqualByComparingTo("10");
    }

    private Transaction trade(long id, TransactionType type, String price, OffsetDateTime date) {
        return new Transaction(id,1L,type,"ABC",BigDecimal.ONE,new BigDecimal(price),BigDecimal.ZERO,Currency.USD,date);
    }
}
