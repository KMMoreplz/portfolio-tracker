package com.mikhail.portfolio.analytics;

import com.mikhail.common.domain.Currency;
import com.mikhail.portfolio.analytics.LedgerAnalyticsRepository.*;
import com.mikhail.portfolio.service.ExchangeRateProvider;

import java.math.BigDecimal;
import java.math.MathContext;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Collectors;

public final class LedgerFinancials {
    private LedgerFinancials() {}
    private static final BigDecimal ZERO = BigDecimal.ZERO;
    private static final MathContext MC = MathContext.DECIMAL128;

    record Position(long instrumentId, String ticker, String quantity, String costBasis,
                    String nominal, String nominalCurrency, String cleanTradeBasis,
                    String paidAccruedInterest) {}

    public record Result(String status, List<String> reasons, String currency, LocalDate asOf, String costBasis,
                  String realizedPnl, String unrealizedPnl, String valuationReason, LocalDate firstFactDay,
                  List<Position> positions, Map<String,String> cash, Map<String,String> fees,
                  Map<String,String> taxes, Map<String,String> payoutCredits, Map<String,String> grossPayouts,
                  Map<String,String> netPayouts, Map<String,String> accruedInterest, Map<String,String> principalCredits,
                  String priceEffect, String fxEffect,
                  String realizedPriceEffect, String realizedFxEffect,
                  String unrealizedPriceEffect, String unrealizedFxEffect,
                  String cashFxEffect) {}

    private sealed interface TimelineItem permits EventItem, CouponItem {
        LocalDate day();
        int rank();
    }
    private record EventItem(Event event) implements TimelineItem {
        @Override public LocalDate day() { return event.day(); }
        @Override public int rank() {
            return switch (event.kind()) {
                case "OPENING" -> 0;
                case "BUY" -> 2;
                case "AMORTIZATION" -> 3;
                case "SELL" -> 4;
                case "REDEMPTION" -> 5;
                default -> 6;
            };
        }
    }
    private record CouponItem(Money cash) implements TimelineItem {
        @Override public LocalDate day() { return cash.day(); }
        @Override public int rank() { return 1; }
    }

    static Result summarize(Facts facts, LocalDate day, Currency base, ExchangeRateProvider.Book fx,
                            LedgerValuation.Value valuation, LocalDate firstFactDay) {
        var reasons = new LinkedHashSet<String>();
        if (!facts.scope().manual()) reasons.add("account_history_unconfirmed");
        var byOperation = facts.money().stream().collect(Collectors.groupingBy(Money::operation));
        var cash = new TreeMap<String,BigDecimal>();
        var fees = new TreeMap<String,BigDecimal>();
        var taxes = new TreeMap<String,BigDecimal>();
        var credits = new TreeMap<String,BigDecimal>();
        var gross = new TreeMap<String,BigDecimal>();
        var net = new TreeMap<String,BigDecimal>();
        var interest = new TreeMap<String,BigDecimal>();
        var principal = new TreeMap<String,BigDecimal>();

        boolean cashFxKnown = facts.scope().manual();
        BigDecimal foreignHistRub = ZERO;
        Map<Currency, BigDecimal> foreignBalances = new EnumMap<>(Currency.class);

        var coupons = new ArrayList<CouponItem>();
        for (var m : facts.money()) {
            if (!m.confirmed()) {
                reasons.add(m.disputed() ? "monetary_conflict" : "undated_monetary_fact");
                continue;
            }
            if (m.day().isAfter(day)) continue;
            if (m.cashEffect()) {
                add(cash, m, m.amount());
                if (cashFxKnown) {
                    var c = Currency.fromCode(m.currency());
                    if (c == null) {
                        cashFxKnown = false;
                    } else if (c != base) {
                        var histRub = fx.convert(m.amount(), c, base, m.day());
                        if (histRub == null) {
                            cashFxKnown = false;
                        } else {
                            foreignHistRub = foreignHistRub.add(histRub);
                            addNative(foreignBalances, c, m.amount());
                        }
                    }
                }
            }
            switch (m.component()) {
                case "FEE" -> add(fees, m, m.amount().negate());
                case "DIVIDEND_TAX" -> add(taxes, m, m.amount().negate());
                case "ACCRUED_INTEREST" -> add(interest, m, m.amount());
                case "CASH" -> {
                    switch (m.kind()) {
                        case "ACCOUNT_FEE" -> add(fees, m, m.amount().negate());
                        case "TAX_PAYMENT", "TAX_REFUND" -> add(taxes, m, m.amount().negate());
                        case "BOND_PRINCIPAL_CREDIT" -> add(principal, m, m.amount());
                        case "DIVIDEND", "COUPON" -> {
                            add(credits, m, m.amount());
                            if ("COUPON".equals(m.kind())) coupons.add(new CouponItem(m));
                            var tax = find(byOperation.get(m.operation()), "DIVIDEND_TAX");
                            if (tax == null || !tax.confirmed()) {
                                reasons.add("payout_breakdown_unconfirmed");
                            } else if (tax.cashEffect()) {
                                add(gross, m, m.amount());
                                add(net, m, m.amount());
                                if (!tax.day().isAfter(day)) add(net, tax, tax.amount());
                            } else {
                                add(gross, m, m.amount());
                                add(gross, tax, tax.amount().negate());
                                add(net, m, m.amount());
                            }
                        }
                        default -> { }
                    }
                }
                default -> { }
            }
        }

        BigDecimal cashFxEffect = null;
        if (cashFxKnown) {
            BigDecimal endForeignRub = ZERO;
            for (var entry : foreignBalances.entrySet()) {
                if (entry.getValue().signum() == 0) continue;
                var converted = fx.convert(entry.getValue(), entry.getKey(), base, day);
                if (converted == null) {
                    cashFxKnown = false;
                    break;
                }
                endForeignRub = endForeignRub.add(converted);
            }
            if (cashFxKnown) cashFxEffect = endForeignRub.subtract(foreignHistRub);
        }

        var states = new HashMap<Long, Holding>();
        var tradeDays = new HashMap<InstrumentDay, String>();
        facts.events().forEach(e -> {
            if (!e.day().isAfter(day) && (e.kind().equals("BUY") || e.kind().equals("SELL"))) {
                tradeDays.merge(new InstrumentDay(e.instrument(), e.day()), e.kind(), (a, b) -> a.equals(b) ? a : "MIXED");
            }
        });

        var timeline = new ArrayList<TimelineItem>(facts.events().size() + coupons.size());
        for (var e : facts.events()) {
            if (!e.day().isAfter(day)) timeline.add(new EventItem(e));
        }
        timeline.addAll(coupons);
        timeline.sort(Comparator.comparing(TimelineItem::day).thenComparingInt(TimelineItem::rank));

        var consumedPrincipalOps = new HashSet<UUID>();
        for (var item : timeline) {
            if (item instanceof EventItem(var e)) {
                var h = states.computeIfAbsent(e.instrument(), ignored -> new Holding());
                boolean mixed = "MIXED".equals(tradeDays.get(new InstrumentDay(e.instrument(), e.day())));
                h.apply(e, byOperation, day, base, fx, mixed, reasons, consumedPrincipalOps);
            } else if (item instanceof CouponItem(var coupon)) {
                recoverPaidAciOnCoupon(coupon, states, base, fx, reasons);
            }
        }

        boolean unallocatedPrincipalCredit = facts.money().stream().anyMatch(m ->
                "BOND_PRINCIPAL_CREDIT".equals(m.kind()) && "CASH".equals(m.component())
                        && m.confirmed() && !m.day().isAfter(day) && !consumedPrincipalOps.contains(m.operation()));
        if (unallocatedPrincipalCredit) reasons.add("bond_principal_effect_pending");

        var positions = new ArrayList<Position>();
        BigDecimal basis = facts.scope().manual() ? ZERO : null;
        BigDecimal realized = basis;
        BigDecimal realizedPriceEffect = basis;
        BigDecimal realizedFxEffect = basis;
        BigDecimal revaluedOpenBasis = basis;

        if (unallocatedPrincipalCredit) {
            realized = null;
            realizedPriceEffect = null;
            realizedFxEffect = null;
        }

        for (var instrument : facts.instruments()) {
            var h = states.get(instrument.id());
            if (h == null) continue;
            realized = sum(realized, h.realized);
            realizedPriceEffect = sum(realizedPriceEffect, h.realizedPriceEffect);
            realizedFxEffect = sum(realizedFxEffect, h.realizedFxEffect);
            if (h.quantity.signum() != 0) {
                basis = sum(basis, h.basis);
                revaluedOpenBasis = sum(revaluedOpenBasis, convertMap(h.nativeBasis, day, base, fx));
                positions.add(new Position(instrument.id(), instrument.ticker(), decimal(h.quantity), decimal(h.basis),
                        decimal(h.nominal), h.nominalCurrency, h.isBond ? decimal(h.clean) : null,
                        h.isBond ? decimal(h.paidAci) : null));
            }
        }

        BigDecimal unrealized = sum(valuation.securities(), negate(basis));
        BigDecimal unrealizedFxEffect = null;
        BigDecimal unrealizedPriceEffect = null;
        if (unrealized != null && basis != null && revaluedOpenBasis != null) {
            unrealizedFxEffect = revaluedOpenBasis.subtract(basis);
            unrealizedPriceEffect = valuation.securities().subtract(revaluedOpenBasis);
        }
        BigDecimal priceEffect = sum(realizedPriceEffect, unrealizedPriceEffect);
        BigDecimal fxEffect = sum(realizedFxEffect, unrealizedFxEffect);

        return new Result(reasons.isEmpty() ? "confirmed" : "partial", List.copyOf(reasons), base.getCode(), day,
                decimal(basis), decimal(realized), decimal(unrealized), valuation.reason(), firstFactDay,
                List.copyOf(positions), strings(cash), strings(fees), strings(taxes),
                strings(credits), strings(gross), strings(net), strings(interest), strings(principal),
                decimal(priceEffect), decimal(fxEffect),
                decimal(realizedPriceEffect), decimal(realizedFxEffect),
                decimal(unrealizedPriceEffect), decimal(unrealizedFxEffect),
                decimal(cashFxEffect));
    }

    private static void recoverPaidAciOnCoupon(Money coupon, Map<Long, Holding> states, Currency base,
                                               ExchangeRateProvider.Book fx, Set<String> reasons) {
        Holding target;
        if (coupon.instrumentId() != null) {
            target = states.get(coupon.instrumentId());
            if (target == null || !target.isBond) return;
        } else {
            var activeSameCcy = states.values().stream()
                    .filter(h -> h.isBond && h.quantity.signum() > 0 && coupon.currency().equals(h.nominalCurrency))
                    .toList();
            if (activeSameCcy.size() == 1) {
                target = activeSameCcy.getFirst();
            } else {
                boolean anyOutstandingPaidAci = states.values().stream()
                        .anyMatch(h -> h.isBond && h.quantity.signum() > 0 && coupon.currency().equals(h.nominalCurrency)
                                && (h.paidAci == null || h.paidAci.signum() > 0));
                if (anyOutstandingPaidAci) reasons.add("coupon_aci_allocation_unattributed");
                return;
            }
        }
        if (target.paidAci == null || target.paidAci.signum() <= 0 || target.quantity.signum() <= 0) return;
        var couponBase = amount(coupon, base, fx);
        if (couponBase == null || couponBase.signum() <= 0) return;
        if (couponBase.compareTo(target.paidAci) >= 0) {
            target.paidAci = ZERO;
            if (target.nativePaidAci != null) target.nativePaidAci = new EnumMap<>(Currency.class);
        } else {
            var remaining = target.paidAci.subtract(couponBase);
            target.nativePaidAci = retainMap(target.nativePaidAci, remaining, target.paidAci);
            target.paidAci = remaining;
        }
        target.recomputeBondBasis();
    }

    private record InstrumentDay(long instrument, LocalDate day) {}

    private static final class Holding {
        BigDecimal quantity = ZERO;
        BigDecimal basis = ZERO;
        BigDecimal clean = ZERO;
        BigDecimal paidAci = ZERO;
        BigDecimal feeBasis = ZERO;
        Map<Currency, BigDecimal> nativeBasis = new EnumMap<>(Currency.class);
        Map<Currency, BigDecimal> nativeClean = new EnumMap<>(Currency.class);
        Map<Currency, BigDecimal> nativePaidAci = new EnumMap<>(Currency.class);
        Map<Currency, BigDecimal> nativeFeeBasis = new EnumMap<>(Currency.class);
        BigDecimal realized = ZERO;
        BigDecimal realizedPriceEffect = ZERO;
        BigDecimal realizedFxEffect = ZERO;
        boolean isBond;
        BigDecimal nominal;
        String nominalCurrency;

        void recomputeBondBasis() {
            if (clean != null && paidAci != null && feeBasis != null) {
                basis = clean.add(paidAci).add(feeBasis);
                if (nativeClean != null && nativePaidAci != null && nativeFeeBasis != null) {
                    nativeBasis = combineMaps(nativeClean, nativePaidAci, nativeFeeBasis);
                } else {
                    nativeBasis = null;
                }
            }
        }

        private void invalidateAll(Set<String> reasons, String reason) {
            basis = quantity.signum() == 0 ? ZERO : null;
            clean = isBond && quantity.signum() != 0 ? null : basis;
            feeBasis = basis;
            paidAci = ZERO;
            nativeBasis = quantity.signum() == 0 ? new EnumMap<>(Currency.class) : null;
            nativeClean = isBond && quantity.signum() != 0 ? null : nativeBasis;
            nativeFeeBasis = nativeBasis;
            nativePaidAci = new EnumMap<>(Currency.class);
            clearRealizedEffects();
            reasons.add(reason);
        }

        private void clearRealizedEffects() {
            realized = null;
            realizedPriceEffect = null;
            realizedFxEffect = null;
        }

        private void accumulateRealized(BigDecimal netCashRub, BigDecimal releasedRub,
                                        Map<Currency, BigDecimal> releasedNative, LocalDate fxDay,
                                        Currency base, ExchangeRateProvider.Book fx) {
            var pnl = sum(netCashRub, negate(releasedRub));
            realized = sum(realized, pnl);
            var revaluedReleased = convertMap(releasedNative, fxDay, base, fx);
            if (pnl != null && netCashRub != null && releasedRub != null && revaluedReleased != null) {
                var fxPart = revaluedReleased.subtract(releasedRub);
                var pricePart = netCashRub.subtract(revaluedReleased);
                realizedFxEffect = sum(realizedFxEffect, fxPart);
                realizedPriceEffect = sum(realizedPriceEffect, pricePart);
            } else {
                realizedPriceEffect = null;
                realizedFxEffect = null;
            }
        }

        void apply(Event e, Map<UUID, List<Money>> byOperation, LocalDate asOf, Currency base,
                   ExchangeRateProvider.Book fx, boolean mixed, Set<String> reasons, Set<UUID> consumedPrincipalOps) {
            BigDecimal prevNominal = nominal;
            String prevNominalCurrency = nominalCurrency;
            if (e.nominalAfter() != null || e.nominalBefore() != null) {
                isBond = true;
                if (e.nominalAfter() != null) nominal = e.nominalAfter();
                if (e.nominalCurrency() != null) nominalCurrency = e.nominalCurrency();
            }
            if (e.kind().equals("OPENING")) {
                quantity = e.quantity();
                clean = null;
                nativeClean = null;
                paidAci = ZERO;
                feeBasis = ZERO;
                nativePaidAci = new EnumMap<>(Currency.class);
                nativeFeeBasis = new EnumMap<>(Currency.class);
                if (e.adjusted()) {
                    basis = null;
                    nativeBasis = null;
                } else {
                    basis = convert(e.openingCost(), e.openingCurrency(), e.day(), base, fx);
                    if (basis == null) {
                        nativeBasis = null;
                    } else if (quantity.signum() == 0) {
                        basis = ZERO;
                        nativeBasis = new EnumMap<>(Currency.class);
                    } else {
                        var c = Currency.fromCode(e.openingCurrency());
                        if (c == null) {
                            basis = null;
                            nativeBasis = null;
                        } else {
                            nativeBasis = new EnumMap<>(Currency.class);
                            addNative(nativeBasis, c, e.openingCost());
                        }
                    }
                }
                if (quantity.signum() == 0) basis = ZERO;
                if (basis == null) reasons.add("opening_basis_unconfirmed");
                return;
            }

            var before = quantity;
            quantity = quantity.add(e.quantity());

            if (e.kind().equals("AMORTIZATION") || e.kind().equals("REDEMPTION")) {
                boolean redemption = e.kind().equals("REDEMPTION");
                boolean valid = prevNominal != null && e.nominalBefore() != null && e.nominalAfter() != null
                        && prevNominal.compareTo(e.nominalBefore()) == 0
                        && (prevNominalCurrency == null || prevNominalCurrency.equals(e.nominalCurrency()))
                        && e.nominalBefore().signum() > 0
                        && (redemption ? e.nominalAfter().signum() == 0 && quantity.signum() == 0
                                : e.nominalAfter().signum() > 0 && e.nominalAfter().compareTo(e.nominalBefore()) < 0 && quantity.signum() >= 0);
                if (!valid) {
                    invalidateAll(reasons, "bond_nominal_mismatch");
                    return;
                }
                BigDecimal releasedBasis;
                Map<Currency, BigDecimal> releasedNative;
                if (redemption) {
                    releasedBasis = basis;
                    releasedNative = nativeBasis;
                    basis = ZERO;
                    clean = ZERO;
                    feeBasis = ZERO;
                    paidAci = ZERO;
                    nativeBasis = new EnumMap<>(Currency.class);
                    nativeClean = new EnumMap<>(Currency.class);
                    nativeFeeBasis = new EnumMap<>(Currency.class);
                    nativePaidAci = new EnumMap<>(Currency.class);
                } else {
                    var drop = e.nominalBefore().subtract(e.nominalAfter());
                    if (clean != null && feeBasis != null) {
                        var relClean = proportional(clean, drop, e.nominalBefore());
                        var relFee = proportional(feeBasis, drop, e.nominalBefore());
                        clean = subtract(clean, relClean);
                        feeBasis = subtract(feeBasis, relFee);
                        releasedBasis = sum(relClean, relFee);
                        var relNatClean = proportionalMap(nativeClean, drop, e.nominalBefore());
                        var relNatFee = proportionalMap(nativeFeeBasis, drop, e.nominalBefore());
                        nativeClean = subtractMap(nativeClean, relNatClean);
                        nativeFeeBasis = subtractMap(nativeFeeBasis, relNatFee);
                        releasedNative = combineMaps(relNatClean, relNatFee);
                        recomputeBondBasis();
                    } else {
                        releasedBasis = proportional(basis, drop, e.nominalBefore());
                        basis = subtract(basis, releasedBasis);
                        releasedNative = proportionalMap(nativeBasis, drop, e.nominalBefore());
                        nativeBasis = subtractMap(nativeBasis, releasedNative);
                    }
                }
                UUID principalOp = e.principalCashOperation();
                var principalCash = principalOp == null ? null
                        : find(byOperation.getOrDefault(principalOp, List.of()), "CASH");
                if (principalOp == null || principalCash == null || !principalCash.confirmed() || principalCash.day().isAfter(asOf)) {
                    clearRealizedEffects();
                    reasons.add("bond_principal_credit_pending");
                    return;
                }
                consumedPrincipalOps.add(principalCash.operation());
                var cashRub = amount(principalCash, base, fx);
                if (cashRub == null || releasedBasis == null) {
                    clearRealizedEffects();
                    reasons.add("bond_principal_cash_or_fx_unavailable");
                    return;
                }
                accumulateRealized(cashRub, releasedBasis, releasedNative, principalCash.day(), base, fx);
                return;
            }

            if (mixed || e.adjusted() || quantity.signum() < 0 || before.signum() < 0) {
                invalidateAll(reasons, mixed ? "trade_order_unconfirmed" : "position_basis_unconfirmed");
                return;
            }

            var parts = byOperation.getOrDefault(e.operation(), List.of());
            var cashPart = find(parts, "CASH");
            var fee = find(parts, "FEE");
            var accrual = find(parts, "ACCRUED_INTEREST");

            if (isBond) {
                if (e.kind().equals("BUY")) {
                    var cleanCashRub = amount(cashPart, base, fx);
                    if (fee != null && !fee.cashEffect()) cleanCashRub = sum(cleanCashRub, negate(amount(fee, base, fx)));
                    if (accrual != null && !accrual.cashEffect()) cleanCashRub = sum(cleanCashRub, negate(amount(accrual, base, fx)));
                    var feeCostRub = fee == null ? ZERO : negate(amount(fee, base, fx));
                    var aciCostRub = accrual == null ? ZERO : negate(amount(accrual, base, fx));
                    if (cleanCashRub == null || feeCostRub == null || aciCostRub == null) {
                        reasons.add("trade_cash_or_fx_unavailable");
                    }
                    clean = sum(clean, negate(cleanCashRub));
                    feeBasis = sum(feeBasis, feeCostRub);
                    paidAci = sum(paidAci, aciCostRub);

                    var cleanNative = nativeCleanCash(cashPart, fee, accrual);
                    if (cleanNative != null && nativeClean != null) addMapNegated(nativeClean, cleanNative);
                    else nativeClean = null;

                    if (fee != null) {
                        var fc = fee.confirmed() ? Currency.fromCode(fee.currency()) : null;
                        if (fc != null && nativeFeeBasis != null) addNative(nativeFeeBasis, fc, fee.amount().negate());
                        else nativeFeeBasis = null;
                    }
                    if (accrual != null) {
                        var ac = accrual.confirmed() ? Currency.fromCode(accrual.currency()) : null;
                        if (ac != null && nativePaidAci != null) addNative(nativePaidAci, ac, accrual.amount().negate());
                        else nativePaidAci = null;
                    }
                    if (clean != null && feeBasis != null && paidAci != null) {
                        recomputeBondBasis();
                    } else {
                        basis = sum(basis, negate(sum(cleanCashRub, sum(negate(feeCostRub), negate(aciCostRub)))));
                        nativeBasis = null;
                    }
                } else {
                    BigDecimal releasedBasis;
                    Map<Currency, BigDecimal> releasedNative = releaseMap(nativeBasis, before.subtract(quantity), before);
                    nativeBasis = retainMap(nativeBasis, quantity, before);
                    if (clean != null && feeBasis != null && paidAci != null) {
                        var afterClean = retain(clean, quantity, before);
                        var afterFee = retain(feeBasis, quantity, before);
                        var afterAci = retain(paidAci, quantity, before);
                        releasedBasis = sum(sum(clean, negate(afterClean)),
                                sum(sum(feeBasis, negate(afterFee)), sum(paidAci, negate(afterAci))));
                        clean = afterClean;
                        feeBasis = afterFee;
                        paidAci = afterAci;
                        nativeClean = retainMap(nativeClean, quantity, before);
                        nativeFeeBasis = retainMap(nativeFeeBasis, quantity, before);
                        nativePaidAci = retainMap(nativePaidAci, quantity, before);
                        recomputeBondBasis();
                    } else {
                        var afterBasis = retain(basis, quantity, before);
                        releasedBasis = sum(basis, negate(afterBasis));
                        basis = afterBasis;
                        if (quantity.signum() == 0) {
                            clean = ZERO;
                            nativeClean = new EnumMap<>(Currency.class);
                        }
                    }
                    var netCash = amount(cashPart, base, fx);
                    if (fee != null && fee.cashEffect()) netCash = sum(netCash, amount(fee, base, fx));
                    if (accrual != null && accrual.cashEffect()) netCash = sum(netCash, amount(accrual, base, fx));
                    if (netCash == null) reasons.add("trade_cash_or_fx_unavailable");
                    accumulateRealized(netCash, releasedBasis, releasedNative, e.day(), base, fx);
                }
                return;
            }

            // Ordinary equity BUY/SELL
            var netCash = amount(cashPart, base, fx);
            if (fee != null && fee.cashEffect()) netCash = sum(netCash, amount(fee, base, fx));
            if (netCash == null) reasons.add("trade_cash_or_fx_unavailable");
            if (e.kind().equals("BUY")) {
                basis = sum(basis, negate(netCash));
                if (cashPart != null && cashPart.confirmed() && (fee == null || !fee.cashEffect() || fee.confirmed())) {
                    var cc = Currency.fromCode(cashPart.currency());
                    if (cc != null && nativeBasis != null) {
                        addNative(nativeBasis, cc, cashPart.amount().negate());
                        if (fee != null && fee.cashEffect()) {
                            var fc = Currency.fromCode(fee.currency());
                            if (fc != null) addNative(nativeBasis, fc, fee.amount().negate());
                            else nativeBasis = null;
                        }
                    } else {
                        nativeBasis = null;
                    }
                } else {
                    nativeBasis = null;
                }
            } else {
                var after = retain(basis, quantity, before);
                var disposed = sum(basis, negate(after));
                var releasedNative = releaseMap(nativeBasis, before.subtract(quantity), before);
                nativeBasis = retainMap(nativeBasis, quantity, before);
                basis = after;
                accumulateRealized(netCash, disposed, releasedNative, e.day(), base, fx);
            }
        }
    }

    private static Map<Currency, BigDecimal> nativeCleanCash(Money cashPart, Money fee, Money accrual) {
        if (cashPart == null || !cashPart.confirmed()) return null;
        var cc = Currency.fromCode(cashPart.currency());
        if (cc == null) return null;
        var out = new EnumMap<Currency, BigDecimal>(Currency.class);
        addNative(out, cc, cashPart.amount());
        if (fee != null && !fee.cashEffect()) {
            if (!fee.confirmed()) return null;
            var fc = Currency.fromCode(fee.currency());
            if (fc == null) return null;
            addNative(out, fc, fee.amount().negate());
        }
        if (accrual != null && !accrual.cashEffect()) {
            if (!accrual.confirmed()) return null;
            var ac = Currency.fromCode(accrual.currency());
            if (ac == null) return null;
            addNative(out, ac, accrual.amount().negate());
        }
        return out;
    }

    private static BigDecimal retain(BigDecimal value, BigDecimal after, BigDecimal before) {
        if (after.signum() == 0) return ZERO;
        return value == null || before.signum() <= 0 ? null : value.multiply(after, MC).divide(before, MC);
    }

    private static BigDecimal proportional(BigDecimal value, BigDecimal part, BigDecimal whole) {
        if (value == null || whole == null || whole.signum() <= 0) return null;
        if (part.signum() == 0) return ZERO;
        if (part.compareTo(whole) == 0) return value;
        return value.multiply(part, MC).divide(whole, MC);
    }

    private static BigDecimal subtract(BigDecimal a, BigDecimal b) {
        return a == null || b == null ? null : a.subtract(b);
    }

    private static Map<Currency, BigDecimal> retainMap(Map<Currency, BigDecimal> map, BigDecimal after, BigDecimal before) {
        if (after.signum() == 0) return new EnumMap<>(Currency.class);
        if (map == null || before.signum() <= 0) return null;
        var out = new EnumMap<Currency, BigDecimal>(Currency.class);
        for (var e : map.entrySet()) {
            var val = retain(e.getValue(), after, before);
            if (val != null && val.signum() != 0) out.put(e.getKey(), val);
        }
        return out;
    }

    private static Map<Currency, BigDecimal> proportionalMap(Map<Currency, BigDecimal> map, BigDecimal part, BigDecimal whole) {
        if (map == null || whole == null || whole.signum() <= 0) return null;
        var out = new EnumMap<Currency, BigDecimal>(Currency.class);
        for (var e : map.entrySet()) {
            var val = proportional(e.getValue(), part, whole);
            if (val != null && val.signum() != 0) out.put(e.getKey(), val);
        }
        return out;
    }

    private static Map<Currency, BigDecimal> releaseMap(Map<Currency, BigDecimal> map, BigDecimal part, BigDecimal whole) {
        return proportionalMap(map, part, whole);
    }

    private static Map<Currency, BigDecimal> subtractMap(Map<Currency, BigDecimal> a, Map<Currency, BigDecimal> b) {
        if (a == null || b == null) return null;
        var out = new EnumMap<Currency, BigDecimal>(Currency.class);
        a.forEach((c, v) -> addNative(out, c, v));
        b.forEach((c, v) -> addNative(out, c, v.negate()));
        return out;
    }

    @SafeVarargs
    private static Map<Currency, BigDecimal> combineMaps(Map<Currency, BigDecimal>... maps) {
        var out = new EnumMap<Currency, BigDecimal>(Currency.class);
        for (var m : maps) {
            if (m == null) return null;
            m.forEach((c, v) -> addNative(out, c, v));
        }
        return out;
    }

    private static void addMapNegated(Map<Currency, BigDecimal> target, Map<Currency, BigDecimal> delta) {
        delta.forEach((c, v) -> addNative(target, c, v.negate()));
    }

    private static void addNative(Map<Currency, BigDecimal> map, Currency c, BigDecimal amount) {
        if (amount == null || amount.signum() == 0) return;
        map.merge(c, amount, (a, b) -> {
            var s = a.add(b);
            return s.signum() == 0 ? null : s;
        });
    }

    private static BigDecimal convertMap(Map<Currency, BigDecimal> map, LocalDate day, Currency base, ExchangeRateProvider.Book fx) {
        if (map == null) return null;
        BigDecimal total = ZERO;
        for (var e : map.entrySet()) {
            if (e.getValue().signum() == 0) continue;
            var converted = fx.convert(e.getValue(), e.getKey(), base, day);
            if (converted == null) return null;
            total = total.add(converted);
        }
        return total;
    }

    static BigDecimal amount(Money fact, Currency base, ExchangeRateProvider.Book fx) {
        return fact == null || !fact.confirmed() ? null : convert(fact.amount(), fact.currency(), fact.day(), base, fx);
    }

    public static BigDecimal convert(BigDecimal amount, String currency, LocalDate day, Currency base, ExchangeRateProvider.Book fx) {
        var from = currency == null ? null : Currency.fromCode(currency);
        return amount == null || from == null ? null : fx.convert(amount, from, base, day);
    }

    static BigDecimal sum(BigDecimal a, BigDecimal b) { return a == null || b == null ? null : a.add(b); }
    private static BigDecimal negate(BigDecimal amount) { return amount == null ? null : amount.negate(); }
    private static Money find(List<Money> parts, String key) {
        return parts.stream().filter(m -> m.component().equals(key)).findFirst().orElse(null);
    }
    private static void add(Map<String,BigDecimal> map, Money m, BigDecimal value) { map.merge(m.currency(), value, BigDecimal::add); }
    static String decimal(BigDecimal n) { return n == null ? null : n.stripTrailingZeros().toPlainString(); }
    static Map<String,String> strings(Map<String,BigDecimal> amounts) {
        var strings = new TreeMap<String,String>();
        amounts.forEach((c, a) -> strings.put(c, decimal(a)));
        return strings;
    }
}
