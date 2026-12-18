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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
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

    public record Credit(UUID operationId,String kind,String cashType,LocalDate cashDate,String currency,String amount,
                         String instrumentTicker,String matchStatus,LocalDate matchedRecordDate,String instrumentName) {
        public Credit(UUID operationId,String kind,String cashType,LocalDate cashDate,String currency,String amount) {
            this(operationId,kind,cashType,cashDate,currency,amount,null,null,null,null);
        }
    }
    public record Announcement(String kind,String ticker,LocalDate declaredDate,LocalDate lastBuyDate,LocalDate recordDate,
                               LocalDate paymentDate,String currency,String amountPerShare,String source,
                               String entitlementQuantity,String entitlementReason,
                               String matchStatus,UUID matchedOperationId,LocalDate matchedCashDate,String matchedAmount) {
        public Announcement(String kind,String ticker,LocalDate declaredDate,LocalDate lastBuyDate,LocalDate recordDate,
                            LocalDate paymentDate,String currency,String amountPerShare,String source,
                            String entitlementQuantity,String entitlementReason) {
            this(kind,ticker,declaredDate,lastBuyDate,recordDate,paymentDate,currency,amountPerShare,source,
                    entitlementQuantity,entitlementReason,null,null,null,null);
        }
    }
    public record Forecast(String kind,String ticker,LocalDate from,LocalDate through,String currency,String estimate,String assumptions) {}
    public record Calendar(String status,boolean announcementsAvailable,boolean cutoffTimeAvailable,String cutoffCeilingReason,
                           List<Credit> facts,List<Announcement> announcements,List<Forecast> forecast) {
        public Calendar(String status,boolean announcementsAvailable,List<Credit> facts,
                        List<Announcement> announcements,List<Forecast> forecast) {
            this(status,announcementsAvailable,false,null,facts,announcements,forecast);
        }
    }

    @Transactional(readOnly = true,isolation = Isolation.REPEATABLE_READ)
    public Calendar calendar(long owner,UUID account,LocalDate day) {
        var ledger = repository.facts(owner,account,day);
        Map<Long,Instrument> instrumentsById = new HashMap<>();
        for (var instrument : ledger.instruments()) instrumentsById.put(instrument.id(),instrument);
        var cashFacts = ledger.money().stream().filter(m -> m.confirmed() && m.component().equals("CASH")
                        && (m.kind().equals("DIVIDEND") || m.kind().equals("COUPON") || m.kind().equals("BOND_PRINCIPAL_CREDIT")))
                .toList();
        var pendingAnnouncements = new ArrayList<PendingAnnouncement>();
        var forecasts = new ArrayList<Forecast>();
        boolean available = ledger.scope().manual();
        var sawProvenCutoff = false;
        var sawLackingCutoff = false;
        String ceilingReason = null;
        for (var instrument : ledger.instruments()) {
            try {
                var payload = market.dividends(instrument.ticker()).orElse(null);
                if (payload == null || !instrument.ticker().equals(payload.ticker()) || "none".equals(payload.source())) {
                    available = false;
                    if (payload != null && ceilingReason == null && payload.cutoffCeilingReason() != null) {
                        ceilingReason = payload.cutoffCeilingReason();
                    }
                    continue;
                }
                if (Boolean.FALSE.equals(payload.cutoffTimeAvailable())) {
                    sawLackingCutoff = true;
                    if (ceilingReason == null && payload.cutoffCeilingReason() != null) {
                        ceilingReason = payload.cutoffCeilingReason();
                    }
                }
                var payoutRows = Stream.concat(stream(payload.upcoming()),stream(payload.past())).distinct()
                        .filter(row -> instrument.ticker().equals(row.ticker()) && row.declaredDate() != null
                                && !row.declaredDate().isAfter(day)).toList();
                var events = ledger.events().stream().filter(e -> e.instrument() == instrument.id()).toList();
                for (var item : payoutRows) {
                    var right = entitled(instrument,item,events,day);
                    boolean notHeld = right != null && right.signum() == 0;
                    if (right != null) {
                        sawProvenCutoff = true;
                    } else {
                        sawLackingCutoff = true;
                        if (ceilingReason == null) {
                            ceilingReason = payload.cutoffCeilingReason() != null
                                    ? payload.cutoffCeilingReason()
                                    : "source_lacks_intraday_cutoff";
                        }
                    }
                    pendingAnnouncements.add(new PendingAnnouncement(instrument.id(),notHeld,
                            new Announcement(right == null ? "announcement" : right.signum() > 0 ? "entitlement" : "announcement",
                                    item.ticker(),item.declaredDate(),item.exDate(),item.recordDate(),item.paymentDate(),item.currency(),
                                    LedgerFinancials.decimal(item.amountPerShare()),item.source(),LedgerFinancials.decimal(right),
                                    right == null ? "settled_cutoff_unconfirmed" : notHeld ? "not_held_at_cutoff" : null)));
                }
                forecast(instrument,payoutRows,events,day,forecasts);
            } catch (MarketDataUnavailableException ignored) {
                available = false;
            }
        }
        var matched = matchCreditsAndAnnouncements(cashFacts,pendingAnnouncements,instrumentsById,day);
        var announcements = new ArrayList<>(matched.announcements());
        announcements.sort(Comparator.comparing(Announcement::paymentDate,Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(Announcement::ticker));
        boolean cutoffTimeAvailable = sawProvenCutoff && !sawLackingCutoff && available;
        String effectiveCeilingReason = cutoffTimeAvailable ? null
                : (!available ? (ceilingReason != null ? ceilingReason : "dividend_source_unavailable")
                : (sawLackingCutoff ? (ceilingReason != null ? ceilingReason : "source_lacks_intraday_cutoff") : null));
        return new Calendar(ledger.scope().manual() ? "manual_journal" : "partial_history",available,
                cutoffTimeAvailable,effectiveCeilingReason,matched.credits(),List.copyOf(announcements),List.copyOf(forecasts));
    }

    private record PendingAnnouncement(long instrumentId,boolean notHeldAtCutoff,Announcement announcement) {}
    private record MatchedCalendar(List<Credit> credits,List<Announcement> announcements) {}

    private static MatchedCalendar matchCreditsAndAnnouncements(List<Money> cashFacts,
            List<PendingAnnouncement> pending,Map<Long,Instrument> instrumentsById,LocalDate asOf) {
        int cCount = cashFacts.size();
        int aCount = pending.size();
        List<List<Integer>> cCandidates = new ArrayList<>(cCount);
        int[] aDegree = new int[aCount];
        for (int ci = 0; ci < cCount; ci++) {
            Money m = cashFacts.get(ci);
            List<Integer> matches = new ArrayList<>();
            if ("DIVIDEND".equals(m.kind()) && m.instrumentId() != null
                    && m.amount() != null && m.amount().signum() > 0 && m.day() != null) {
                for (int ai = 0; ai < aCount; ai++) {
                    PendingAnnouncement pa = pending.get(ai);
                    if (isCompatibleCreditForAnnouncement(m,pa,asOf)) {
                        matches.add(ai);
                        aDegree[ai]++;
                    }
                }
            }
            cCandidates.add(matches);
        }
        String[] creditStatus = new String[cCount];
        LocalDate[] creditRecordDate = new LocalDate[cCount];
        String[] annStatus = new String[aCount];
        UUID[] annOpId = new UUID[aCount];
        LocalDate[] annCashDate = new LocalDate[aCount];
        String[] annCashAmount = new String[aCount];
        for (int ci = 0; ci < cCount; ci++) {
            Money m = cashFacts.get(ci);
            if (!"DIVIDEND".equals(m.kind())) continue;
            if (m.instrumentId() == null) {
                creditStatus[ci] = "unattributed";
                continue;
            }
            List<Integer> matches = cCandidates.get(ci);
            if (matches.isEmpty()) {
                creditStatus[ci] = "unmatched";
            } else if (matches.size() == 1) {
                int ai = matches.getFirst();
                if (aDegree[ai] == 1) {
                    creditStatus[ci] = "matched";
                    creditRecordDate[ci] = pending.get(ai).announcement().recordDate();
                    annStatus[ai] = "credited";
                    annOpId[ai] = m.operation();
                    annCashDate[ai] = m.day();
                    annCashAmount[ai] = LedgerFinancials.decimal(m.amount());
                } else {
                    creditStatus[ci] = "ambiguous_match";
                    annStatus[ai] = "ambiguous_match";
                }
            } else {
                creditStatus[ci] = "ambiguous_match";
                for (int ai : matches) annStatus[ai] = "ambiguous_match";
            }
        }
        List<Credit> credits = new ArrayList<>(cCount);
        for (int ci = 0; ci < cCount; ci++) {
            Money m = cashFacts.get(ci);
            Instrument instrument = m.instrumentId() == null ? null : instrumentsById.get(m.instrumentId());
            credits.add(new Credit(m.operation(),"credit",m.kind(),m.day(),m.currency(),
                    LedgerFinancials.decimal(m.amount()),instrument == null ? null : instrument.ticker(),
                    creditStatus[ci],creditRecordDate[ci],instrument == null ? null : instrument.name()));
        }
        List<Announcement> announcements = new ArrayList<>(aCount);
        for (int ai = 0; ai < aCount; ai++) {
            Announcement base = pending.get(ai).announcement();
            announcements.add(new Announcement(base.kind(),base.ticker(),base.declaredDate(),base.lastBuyDate(),
                    base.recordDate(),base.paymentDate(),base.currency(),base.amountPerShare(),base.source(),
                    base.entitlementQuantity(),base.entitlementReason(),annStatus[ai],annOpId[ai],annCashDate[ai],
                    annCashAmount[ai]));
        }
        return new MatchedCalendar(List.copyOf(credits),announcements);
    }

    private static boolean isCompatibleCreditForAnnouncement(Money m,PendingAnnouncement pa,LocalDate asOf) {
        if (pa.notHeldAtCutoff()) return false;
        Announcement a = pa.announcement();
        if (!Objects.equals(m.instrumentId(),pa.instrumentId())) return false;
        if (m.currency() == null || !m.currency().equals(a.currency())) return false;
        LocalDate recordDate = a.recordDate();
        if (recordDate == null || recordDate.isAfter(asOf)) return false;
        if (m.day().isBefore(recordDate)) return false;
        LocalDate latest = a.paymentDate() != null ? a.paymentDate().plusDays(14) : recordDate.plusDays(60);
        return !m.day().isAfter(latest);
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
