package com.mikhail.portfolio.analytics;

import com.mikhail.common.marketdata.MarketCalendar;
import com.mikhail.portfolio.analytics.LedgerAnalyticsRepository.*;
import com.mikhail.portfolio.marketdata.MarketDataClient;
import com.mikhail.portfolio.marketdata.MarketDataDividend;
import com.mikhail.portfolio.marketdata.MarketDataUnavailableException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

@Service
public class LedgerPayoutCalendar {
    private final LedgerAnalyticsRepository repository;
    private final MarketDataClient market;

    LedgerPayoutCalendar(LedgerAnalyticsRepository repository,MarketDataClient market) {
        this.repository = repository;
        this.market = market;
    }

    public record Credit(UUID operationId,String kind,String cashType,LocalDate cashDate,String currency,String amount) {}
    public record Announcement(String kind,String ticker,LocalDate declaredDate,LocalDate lastBuyDate,LocalDate recordDate,
                               LocalDate paymentDate,String currency,String amountPerShare,String source,
                               String entitlementQuantity,String entitlementReason) {}
    public record Forecast(String kind,String ticker,LocalDate from,LocalDate through,String currency,String estimate,String assumptions) {}
    public record Calendar(String status,boolean announcementsAvailable,List<Credit> facts,List<Announcement> announcements,
                           List<Forecast> forecast) {}

    @Transactional(readOnly = true,isolation = Isolation.REPEATABLE_READ)
    public Calendar calendar(long owner,UUID account,LocalDate day) {
        var ledger = repository.facts(owner,account,day);
        var credits = ledger.money().stream().filter(m -> m.confirmed() && m.component().equals("CASH")
                        && (m.kind().equals("DIVIDEND") || m.kind().equals("COUPON") || m.kind().equals("BOND_PRINCIPAL_CREDIT")))
                .map(m -> new Credit(m.operation(),"credit",m.kind(),m.day(),m.currency(),LedgerFinancials.decimal(m.amount()))).toList();
        var announcements = new ArrayList<Announcement>();
        var forecasts = new ArrayList<Forecast>();
        boolean available = ledger.scope().manual();
        for (var instrument : ledger.instruments()) {
            try {
                var payload = market.dividends(instrument.ticker()).orElse(null);
                if (payload == null || !instrument.ticker().equals(payload.ticker()) || "none".equals(payload.source())) {
                    available = false;
                    continue;
                }
                var payoutRows = Stream.concat(stream(payload.upcoming()),stream(payload.past())).distinct()
                        .filter(row -> instrument.ticker().equals(row.ticker()) && row.declaredDate() != null
                                && !row.declaredDate().isAfter(day)).toList();
                var events = ledger.events().stream().filter(e -> e.instrument() == instrument.id()).toList();
                for (var item : payoutRows) {
                    var right = entitled(instrument,item,events,day);
                    announcements.add(new Announcement(right == null ? "announcement" : right.signum() > 0 ? "entitlement" : "announcement",
                            item.ticker(),item.declaredDate(),item.exDate(),item.recordDate(),item.paymentDate(),item.currency(),
                            LedgerFinancials.decimal(item.amountPerShare()),item.source(),LedgerFinancials.decimal(right),
                            right == null ? "settled_cutoff_unconfirmed" : right.signum() == 0 ? "not_held_at_cutoff" : null));
                }
                forecast(instrument,payoutRows,events,day,forecasts);
            } catch (MarketDataUnavailableException ignored) {
                available = false;
            }
        }
        announcements.sort(Comparator.comparing(Announcement::paymentDate,Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(Announcement::ticker));
        return new Calendar(ledger.scope().manual() ? "manual_journal" : "partial_history",available,
                credits,List.copyOf(announcements),List.copyOf(forecasts));
    }

    private static Stream<MarketDataDividend> stream(List<MarketDataDividend> rows) {
        return rows == null ? Stream.empty() : rows.stream().filter(java.util.Objects::nonNull);
    }

    private static BigDecimal entitled(Instrument instrument, MarketDataDividend row,List<Event> events,LocalDate asOf) {
        var proof = row.cutoff();
        if (proof == null || proof.instant() == null || instrument.isin() == null || !instrument.isin().equals(proof.isin())
                || proof.evidence() == null || proof.evidence().isBlank()) return null;
        var cutoff = proof.instant().atZoneSameInstant(MarketCalendar.MOSCOW).toLocalDate();
        if (!cutoff.equals(row.recordDate()) || !cutoff.isBefore(asOf)) return null;
        var quantity = BigDecimal.ZERO;
        for (var e : events) {
            if (e.adjusted() || e.kind().equals("OPENING") && !e.day().isBefore(cutoff)) return null;
            if (e.kind().equals("AMORTIZATION")) continue;
            var settledDay = e.kind().equals("OPENING") && e.nominalAfter() != null ? e.day() : e.settlement();
            if (settledDay == null) {
                if (!e.day().isAfter(cutoff)) return null;
                continue;
            }
            // Date-only delivery cannot establish on which side of an intraday cutoff it happened.
            if (settledDay.equals(cutoff)) return null;
            if (settledDay.isBefore(cutoff)) quantity = quantity.add(e.quantity());
        }
        return quantity.signum() < 0 ? null : quantity;
    }

    private static void forecast(Instrument instrument,List<MarketDataDividend> rows,List<Event> events,LocalDate day,List<Forecast> out) {
        var qty = events.stream().filter(e -> !e.day().isAfter(day)).map(Event::quantity).reduce(BigDecimal.ZERO,BigDecimal::add);
        if (qty.signum() <= 0) return;
        var start = day.minusYears(1);
        var historical = rows.stream().filter(r -> r.paymentDate() != null && r.paymentDate().isAfter(start)
                && !r.paymentDate().isAfter(day)).toList();
        if (historical.isEmpty()) return;
        // Unlike a confirmed entitlement this estimate is explicitly ticker-based and assumes an unchanged position.
        var currency = historical.getFirst().currency();
        if (currency == null || historical.stream().anyMatch(r -> !currency.equals(r.currency())
                || r.amountPerShare() == null || r.amountPerShare().signum() <= 0)) return;
        var estimate = historical.stream().map(MarketDataDividend::amountPerShare).reduce(BigDecimal.ZERO,BigDecimal::add).multiply(qty);
        out.add(new Forecast("estimate",instrument.ticker(),day.plusDays(1),day.plusYears(1),currency,LedgerFinancials.decimal(estimate),
                "Количество не меняется; суммы на бумагу за последние 12 месяцев повторяются. "
                        + "Ориентир по тикеру, без дат, прогноза курса и расчёта налога."));
    }
}
