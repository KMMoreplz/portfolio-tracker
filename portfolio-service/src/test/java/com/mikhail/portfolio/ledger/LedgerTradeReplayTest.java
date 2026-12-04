package com.mikhail.portfolio.ledger;

import com.mikhail.portfolio.ledger.LedgerEffectTime.Granularity;
import com.mikhail.portfolio.ledger.LedgerEffectTime.Role;
import com.mikhail.portfolio.ledger.ManualLedgerPosition.InconsistentHistory;
import com.mikhail.portfolio.ledger.ManualLedgerRepository.TradeFact;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LedgerTradeReplayTest {
    private static final LocalDate DAY = LocalDate.of(2026, 11, 23);

    @ParameterizedTest
    @CsvSource({"7, false", "7, true", "8, false", "8, true"})
    void fullCloseMakesReopenedBasisIndependentOfEarlierSameDayOrders(int extraBuys, boolean reverse) {
        var facts = oldPosition(extraBuys);
        facts.add(trade(DAY, 12, -10 - extraBuys, 200));
        facts.add(trade(DAY, 13, 2, -60));

        assertFreshPurchase(LedgerTradeReplay.project(null, reverse ? facts.reversed() : facts));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void fullCloseOnNextDayClearsOnlyTheOldOrderPartial(boolean reverse) {
        var facts = oldPosition(11);
        assertThat(LedgerTradeReplay.project(null, facts).orderPartial()).isTrue();
        facts.add(trade(DAY.plusDays(1), 9, -21, 210));
        facts.add(trade(DAY.plusDays(1), 10, 2, -60));

        assertFreshPurchase(LedgerTradeReplay.project(null, reverse ? facts.reversed() : facts));
    }

    @ParameterizedTest
    @CsvSource({"false, false", "true, false", "false, true"})
    void partialSaleOrUnprovedCloseBeforePurchaseDoesNotResetCost(boolean nextDay, boolean tied) {
        var facts = oldPosition(11);
        var saleDay = nextDay ? DAY.plusDays(1) : DAY;
        facts.add(trade(saleDay, 12, tied ? -21 : -20, 200));
        facts.add(trade(saleDay, tied ? 12 : 13, 2, -60));

        var result = LedgerTradeReplay.project(null, facts.reversed());
        assertThat(result.position().quantity()).isEqualByComparingTo(tied ? "2" : "3");
        assertThat(result.orderPartial()).isTrue();
        assertThat(result.position().basis().map(ManualLedgerPosition.Basis::acquisitionCost)).isEmpty();
    }

    @Test
    void laterZeroDoesNotEraseUnsupportedEarlierPrefix() {
        var facts = oldPosition(8);
        facts.add(trade(DAY, 8, -1, 13));
        facts.add(trade(DAY, 12, -17, 200));
        facts.add(trade(DAY, 13, 2, -60));

        assertThatThrownBy(() -> LedgerTradeReplay.project(null, facts.reversed()))
                .isInstanceOf(InconsistentHistory.class).hasMessageContaining("holdings");
    }

    @Test
    void tiedClosingSalesCanTogetherProveTheReset() {
        var facts = oldPosition(8);
        facts.add(trade(DAY, 12, -10, 120));
        facts.add(trade(DAY, 12, -8, 100));
        facts.add(trade(DAY, 13, 2, -60));

        assertFreshPurchase(LedgerTradeReplay.project(null, facts.reversed()));
    }

    private static void assertFreshPurchase(LedgerTradeReplay.Result result) {
        assertThat(result.position().quantity()).isEqualByComparingTo("2");
        assertThat(result.orderPartial()).as("closed history must not make reopened cost order-partial").isFalse();
        assertThat(result.position().basisDisputed()).isFalse();
        var basis = result.position().basis().orElseThrow();
        assertThat(basis.currency()).isEqualTo("RUB");
        assertThat(basis.acquisitionCost().toDecimal(0)).isEqualByComparingTo("60");
        assertThat(basis.capitalizedPurchaseFee()).hasValueSatisfying(fee -> assertThat(fee.toDecimal(0)).isEqualByComparingTo("0"));
        assertThat(basis.confirmedTotal().toDecimal(0)).isEqualByComparingTo("60");
    }

    private static List<TradeFact> oldPosition(int extraBuys) {
        var facts = new ArrayList<TradeFact>();
        facts.add(trade(DAY, 9, 10, -100));
        facts.add(trade(DAY, 10, -1, 13));
        facts.add(trade(DAY, 10, 1, -20));
        for (int i = 0; i < extraBuys; i++) facts.add(trade(DAY, 11, 1, -10));
        return facts;
    }

    private static TradeFact trade(LocalDate day, int hour, int quantity, int cash) {
        var time = new LedgerEffectTime(Role.EXECUTION, Granularity.SECOND,
                "%sT%02d:00:00+03:00".formatted(day, hour), "fixture-clock", "Scoped execution proof");
        return new TradeFact(quantity > 0, day, BigDecimal.valueOf(quantity), "RUB", "RUB",
                BigDecimal.valueOf(cash), null, null, false, false, false, false, false, false, time);
    }
}
