package com.mikhail.portfolio.analytics;

import com.mikhail.common.broker.BrokerPortfolio;
import com.mikhail.common.marketdata.BondCouponSchedule;
import com.mikhail.common.marketdata.MarketCalendar;
import com.mikhail.portfolio.broker.BrokerConnections;
import com.mikhail.portfolio.marketdata.MarketDataClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.LongSupplier;

/**
 * Ожидаемые будущие купоны по текущему снимку облигаций выбранного брокерского счёта.
 * Не изменяет журнал, фактические итоги месяца, деньги, доходность или Kafka.
 */
@Service
public class BrokerCouponScheduleService {
    private static final String SOURCE_NAME = "moex-iss";
    private static final String ZONE = "Europe/Moscow";
    private static final String DECIMAL_PATTERN = "-?(0|[1-9][0-9]*)(\\.[0-9]+)?";
    private static final String ISIN_PATTERN = "[A-Z]{2}[A-Z0-9]{9}[0-9]";
    static final int MAX_METADATA_LOOKUPS = 20;
    static final int MAX_SCHEDULE_LOOKUPS = 20;
    static final Duration DEFAULT_BUDGET = Duration.ofSeconds(10);

    public record Item(LocalDate couponDate, String isin, String ticker, String instrumentName,
                       String amountPerBond, String currency, String quantity, String estimatedAmount,
                       String reason) {}

    public record Issue(String isin, String ticker, String instrumentName, String instrumentId, String reason) {}

    public record ExpectedCoupons(String month, String zone, String asOfDate, String status, String reason,
                                  String snapshotAt, String source, List<Item> coupons, List<Issue> issues) {}

    private static final class BondGroup {
        final String isin;
        String ticker;
        String instrumentName;
        String instrumentId;
        BigDecimal quantity = BigDecimal.ZERO;
        boolean quantityUnknown;

        BondGroup(String isin, String ticker, String instrumentName, String instrumentId) {
            this.isin = isin;
            this.ticker = ticker;
            this.instrumentName = instrumentName;
            this.instrumentId = instrumentId;
        }
    }

    private final BrokerConnections connections;
    private final MarketDataClient market;
    private final Clock clock;
    private final Duration budget;
    private final LongSupplier nanoTime;

    @Autowired
    public BrokerCouponScheduleService(@Autowired(required = false) BrokerConnections connections,
                                       MarketDataClient market) {
        this(connections, market, Clock.system(MarketCalendar.MOSCOW), DEFAULT_BUDGET, System::nanoTime);
    }

    BrokerCouponScheduleService(BrokerConnections connections, MarketDataClient market, Clock clock) {
        this(connections, market, clock, DEFAULT_BUDGET, System::nanoTime);
    }

    BrokerCouponScheduleService(BrokerConnections connections, MarketDataClient market, Clock clock,
                                Duration budget, LongSupplier nanoTime) {
        this.connections = connections;
        this.market = market;
        this.clock = clock;
        this.budget = budget;
        this.nanoTime = nanoTime;
    }

    public ExpectedCoupons expectedCoupons(long owner, UUID account, YearMonth requestedMonth) {
        LocalDate today = LocalDate.now(clock.withZone(MarketCalendar.MOSCOW));
        YearMonth month = requestedMonth != null ? requestedMonth : YearMonth.from(today);
        if (connections == null) {
            return unavailable(month, today, "broker_connection_unavailable");
        }
        // Фиксируем выбранный источник и поколение авторизации до любого удалённого чтения.
        UUID selection = connections.sourceSelection(owner, account);
        String epoch = connections.sourceEpoch(owner, account);
        if (selection == null || epoch == null) {
            return unavailable(month, today, "source_unavailable");
        }

        BrokerPortfolio snapshot;
        try {
            snapshot = connections.currentPortfolio(owner, account);
        } catch (RuntimeException failure) {
            if (!sourceStillSelected(owner, account, selection, epoch)) {
                return unavailable(month, today, "source_unavailable");
            }
            return unavailable(month, today, "snapshot_unavailable");
        }
        if (snapshot == null) {
            if (!sourceStillSelected(owner, account, selection, epoch)) {
                return unavailable(month, today, "source_unavailable");
            }
            return unavailable(month, today, "snapshot_unavailable");
        }

        LocalDate monthStart = month.atDay(1);
        LocalDate monthEnd = month.atEndOfMonth();
        if (monthEnd.isBefore(today)) {
            if (!sourceStillSelected(owner, account, selection, epoch)) {
                return unavailable(month, today, "source_unavailable");
            }
            return new ExpectedCoupons(month.toString(), ZONE, today.toString(), "past_month", null,
                    snapshot.receivedAt(), SOURCE_NAME, List.of(), List.of());
        }

        long started = nanoTime.getAsLong();
        long budgetNanos = budget.toNanos();
        LocalDate from = monthStart.isBefore(today) ? today : monthStart;
        Map<String, BondGroup> groups = new LinkedHashMap<>();
        Map<String, FallbackResolution> metadataCache = new LinkedHashMap<>();
        List<Issue> issues = new ArrayList<>();
        if (snapshot.partial()) {
            issues.add(new Issue(null, null, null, null, "snapshot_partial"));
        }

        int metadataLookups = 0;
        int unresolvedBonds = 0;
        for (BrokerPortfolio.Position position : snapshot.positions()) {
            if (!"bond".equals(position.instrumentType())) {
                continue;
            }
            FallbackResolution resolved = resolveVerifiedIsin(position, metadataCache, started, budgetNanos, metadataLookups);
            if (resolved.performedLookup()) {
                metadataLookups++;
            }
            String isin = resolved.isin();
            if (isin == null) {
                unresolvedBonds++;
                issues.add(new Issue(null, position.ticker(), position.instrumentName(), position.instrumentId(),
                        resolved.reason() != null ? resolved.reason() : "isin_unavailable"));
                continue;
            }
            BondGroup group = groups.computeIfAbsent(isin,
                    key -> new BondGroup(key, position.ticker(), position.instrumentName(), position.instrumentId()));
            if (group.ticker == null && position.ticker() != null) group.ticker = position.ticker();
            if (group.instrumentName == null && position.instrumentName() != null) group.instrumentName = position.instrumentName();
            if (group.instrumentId == null && position.instrumentId() != null) group.instrumentId = position.instrumentId();
            BigDecimal qty = parseDecimal(position.quantity());
            if (qty == null) {
                group.quantityUnknown = true;
            } else if (!group.quantityUnknown) {
                group.quantity = group.quantity.add(qty);
            }
        }

        List<BondGroup> activeBonds = new ArrayList<>();
        for (BondGroup group : groups.values()) {
            if (!group.quantityUnknown && group.quantity.signum() == 0) {
                continue;
            }
            if (!group.quantityUnknown && group.quantity.signum() < 0) {
                issues.add(new Issue(group.isin, group.ticker, group.instrumentName, group.instrumentId, "short_position_unsupported"));
                continue;
            }
            activeBonds.add(group);
        }

        if (activeBonds.isEmpty() && unresolvedBonds == 0) {
            if (!sourceStillSelected(owner, account, selection, epoch)) {
                return unavailable(month, today, "source_unavailable");
            }
            if (snapshot.partial()) {
                return new ExpectedCoupons(month.toString(), ZONE, today.toString(), "partial", "snapshot_partial",
                        snapshot.receivedAt(), SOURCE_NAME, List.of(), List.copyOf(issues));
            }
            return new ExpectedCoupons(month.toString(), ZONE, today.toString(), "no_bonds", null,
                    snapshot.receivedAt(), SOURCE_NAME, List.of(), List.of());
        }

        List<Item> items = new ArrayList<>();
        int failedBonds = 0;
        int scheduleLookups = 0;
        for (BondGroup group : activeBonds) {
            if (budgetExceeded(started, budgetNanos)) {
                failedBonds++;
                issues.add(new Issue(group.isin, group.ticker, group.instrumentName, group.instrumentId, "deadline_exceeded"));
                continue;
            }
            if (scheduleLookups >= MAX_SCHEDULE_LOOKUPS) {
                failedBonds++;
                issues.add(new Issue(group.isin, group.ticker, group.instrumentName, group.instrumentId, "lookup_limit_exceeded"));
                continue;
            }
            scheduleLookups++;
            BondCouponSchedule schedule;
            try {
                schedule = market.bondCoupons(group.isin, from, monthEnd);
            } catch (RuntimeException unavailable) {
                schedule = BondCouponSchedule.unavailable(group.isin, SOURCE_NAME, from, monthEnd, "market_data_unavailable");
            }
            if (schedule == null || BondCouponSchedule.STATUS_UNAVAILABLE.equals(schedule.status())) {
                failedBonds++;
                issues.add(new Issue(group.isin, group.ticker, group.instrumentName, group.instrumentId,
                        schedule == null || schedule.reason() == null ? "moex_unavailable" : schedule.reason()));
                continue;
            }
            if (BondCouponSchedule.STATUS_NOT_FOUND.equals(schedule.status())) {
                issues.add(new Issue(group.isin, group.ticker, group.instrumentName, group.instrumentId, "bond_not_covered"));
                continue;
            }
            if (!BondCouponSchedule.STATUS_AVAILABLE.equals(schedule.status())
                    && !BondCouponSchedule.STATUS_PARTIAL.equals(schedule.status())) {
                failedBonds++;
                issues.add(new Issue(group.isin, group.ticker, group.instrumentName, group.instrumentId, "invalid_response"));
                continue;
            }
            if (BondCouponSchedule.STATUS_PARTIAL.equals(schedule.status())) {
                issues.add(new Issue(group.isin, group.ticker, group.instrumentName, group.instrumentId,
                        schedule.reason() == null ? "schedule_incomplete" : schedule.reason()));
            }
            Map<LocalDate, Item> deduped = new LinkedHashMap<>();
            for (BondCouponSchedule.Coupon coupon : schedule.coupons()) {
                if (coupon == null || !group.isin.equals(coupon.isin()) || coupon.couponDate() == null
                        || coupon.couponDate().isBefore(from) || coupon.couponDate().isAfter(monthEnd)) {
                    continue;
                }
                Item candidate = buildItem(group, coupon);
                Item existing = deduped.get(coupon.couponDate());
                if (existing == null) {
                    deduped.put(coupon.couponDate(), candidate);
                } else if (!sameCoupon(existing, candidate)) {
                    deduped.put(coupon.couponDate(), new Item(coupon.couponDate(), group.isin, group.ticker,
                            group.instrumentName, null, null, group.quantityUnknown ? null : formatQty(group.quantity),
                            null, "conflicting_coupon_data"));
                    issues.add(new Issue(group.isin, group.ticker, group.instrumentName, group.instrumentId, "conflicting_coupon_data"));
                }
            }
            items.addAll(deduped.values());
            if (group.quantityUnknown) {
                issues.add(new Issue(group.isin, group.ticker, group.instrumentName, group.instrumentId, "unknown_quantity"));
            }
        }

        // Повторная проверка авторизации после всех сетевых обращений: отзыв в процессе не отдаёт старые данные.
        if (!sourceStillSelected(owner, account, selection, epoch)) {
            return unavailable(month, today, "source_unavailable");
        }

        items.sort(Comparator.comparing(Item::couponDate)
                .thenComparing(Item::isin, Comparator.nullsLast(String::compareTo))
                .thenComparing(Item::ticker, Comparator.nullsLast(String::compareTo)));

        if (activeBonds.size() > 0 && failedBonds == activeBonds.size() && unresolvedBonds == 0 && items.isEmpty()) {
            return new ExpectedCoupons(month.toString(), ZONE, today.toString(), "unavailable", "schedule_unavailable",
                    snapshot.receivedAt(), SOURCE_NAME, List.of(), List.copyOf(issues));
        }
        boolean hasItemGap = items.stream().anyMatch(item -> item.reason() != null);
        String status = issues.isEmpty() && !hasItemGap ? "available" : "partial";
        String reason = "partial".equals(status) ? "partial_coverage" : null;
        return new ExpectedCoupons(month.toString(), ZONE, today.toString(), status, reason,
                snapshot.receivedAt(), SOURCE_NAME, List.copyOf(items), List.copyOf(issues));
    }

    private Item buildItem(BondGroup group, BondCouponSchedule.Coupon coupon) {
        BigDecimal amount = parseDecimal(coupon.amountPerBond());
        if (amount != null && amount.signum() < 0) {
            amount = null;
        }
        String currency = coupon.currency() != null && coupon.currency().matches("[A-Z]{3}") ? coupon.currency() : null;
        BigDecimal quantity = group.quantityUnknown ? null : group.quantity;
        String reason = coupon.reason();
        if (reason == null && amount == null) {
            reason = "unknown_amount";
        } else if (reason == null && currency == null) {
            reason = "unknown_currency";
        } else if (reason == null && quantity == null) {
            reason = "unknown_quantity";
        }
        String estimated = amount != null && currency != null && quantity != null && quantity.signum() > 0 && coupon.reason() == null
                ? formatMoney(amount.multiply(quantity))
                : null;
        return new Item(
                coupon.couponDate(),
                group.isin,
                group.ticker,
                group.instrumentName,
                amount == null ? null : formatMoney(amount),
                currency,
                quantity == null ? null : formatQty(quantity),
                estimated,
                reason);
    }

    private record FallbackResolution(String isin, String reason, boolean performedLookup) {}

    private boolean budgetExceeded(long started, long budgetNanos) {
        return budgetNanos >= 0 && nanoTime.getAsLong() - started >= budgetNanos;
    }

    /**
     * Выпуск определяется по подтверждённому ISIN из брокера либо по строгому совпадению FIGI у поставщика метаданных.
     * Один тикер или название не считаются доказательством соответствия выпуска.
     * Повторяющиеся позиции с тем же FIGI/тикером кэшируются в пределах одного запроса.
     */
    private FallbackResolution resolveVerifiedIsin(BrokerPortfolio.Position position,
                                                   Map<String, FallbackResolution> cache,
                                                   long started, long budgetNanos, int usedLookups) {
        if (isValidIsin(position.isin())) {
            return new FallbackResolution(position.isin(), null, false);
        }
        if (position.instrumentId() == null || position.instrumentId().isBlank()
                || position.ticker() == null || position.ticker().isBlank()) {
            return new FallbackResolution(null, "isin_unavailable", false);
        }
        String cacheKey = position.instrumentId() + "\0" + position.ticker();
        FallbackResolution cached = cache.get(cacheKey);
        if (cached != null) {
            return new FallbackResolution(cached.isin(), cached.reason(), false);
        }
        if (budgetExceeded(started, budgetNanos)) {
            return new FallbackResolution(null, "deadline_exceeded", false);
        }
        if (usedLookups >= MAX_METADATA_LOOKUPS) {
            return new FallbackResolution(null, "lookup_limit_exceeded", false);
        }
        FallbackResolution fresh;
        try {
            var info = market.instrumentInfo(position.ticker(), null).orElse(null);
            if (info == null || !isValidIsin(info.isin()) || info.identity() == null || !info.identity().isBond()
                    || info.identity().figi() == null || !position.instrumentId().equals(info.identity().figi())) {
                fresh = new FallbackResolution(null, "isin_unavailable", true);
            } else {
                fresh = new FallbackResolution(info.isin(), null, true);
            }
        } catch (RuntimeException unavailable) {
            fresh = new FallbackResolution(null, "market_data_unavailable", true);
        }
        cache.put(cacheKey, fresh);
        return fresh;
    }

    private boolean sourceStillSelected(long owner, UUID account, UUID selection, String epoch) {
        String afterEpoch = connections.sourceEpoch(owner, account);
        if (!epoch.equals(afterEpoch)) {
            return false;
        }
        return selection.equals(connections.sourceSelection(owner, account));
    }

    private static ExpectedCoupons unavailable(YearMonth month, LocalDate today, String reason) {
        return new ExpectedCoupons(month.toString(), ZONE, today.toString(), "unavailable", reason,
                null, SOURCE_NAME, List.of(), List.of());
    }

    private static boolean sameCoupon(Item left, Item right) {
        return Objects.equals(left.isin(), right.isin())
                && Objects.equals(left.couponDate(), right.couponDate())
                && Objects.equals(left.amountPerBond(), right.amountPerBond())
                && Objects.equals(left.currency(), right.currency())
                && Objects.equals(left.quantity(), right.quantity())
                && Objects.equals(left.estimatedAmount(), right.estimatedAmount())
                && Objects.equals(left.reason(), right.reason());
    }

    private static boolean isValidIsin(String value) {
        return value != null && value.matches(ISIN_PATTERN);
    }

    private static BigDecimal parseDecimal(String value) {
        if (value == null || !value.matches(DECIMAL_PATTERN)) {
            return null;
        }
        return new BigDecimal(value);
    }

    private static String formatMoney(BigDecimal value) {
        BigDecimal normalized = value.stripTrailingZeros();
        if (normalized.signum() == 0) {
            return "0.00";
        }
        return normalized.scale() < 2
                ? normalized.setScale(2, RoundingMode.UNNECESSARY).toPlainString()
                : normalized.toPlainString();
    }

    private static String formatQty(BigDecimal value) {
        BigDecimal normalized = value.stripTrailingZeros();
        return normalized.signum() == 0 ? "0" : normalized.toPlainString();
    }
}
