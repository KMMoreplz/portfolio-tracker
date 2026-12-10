package com.mikhail.portfolio.analytics;

import com.mikhail.common.domain.Currency;
import com.mikhail.portfolio.service.ExchangeRateProvider;
import com.mikhail.portfolio.analytics.LedgerAnalyticsRepository.*;

import java.math.BigDecimal;
import java.math.MathContext;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

public final class LedgerFinancials {
    private LedgerFinancials() {}
    private static final BigDecimal ZERO = BigDecimal.ZERO;
    private static final MathContext MC = MathContext.DECIMAL128;

    record Position(long instrumentId, String ticker, String quantity, String costBasis,
                    String nominal, String nominalCurrency, String cleanTradeBasis) {}
    public record Result(String status, List<String> reasons, String currency, LocalDate asOf, String costBasis,
                  String realizedPnl, String unrealizedPnl, String valuationReason, LocalDate firstFactDay,
                  List<Position> positions, Map<String,String> cash, Map<String,String> fees,
                  Map<String,String> taxes, Map<String,String> payoutCredits, Map<String,String> grossPayouts,
                  Map<String,String> netPayouts, Map<String,String> accruedInterest, Map<String,String> principalCredits) {}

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
        for (var m : facts.money()) {
            if (!m.confirmed()) {
                reasons.add(m.disputed() ? "monetary_conflict" : "undated_monetary_fact");
                continue;
            }
            if (m.day().isAfter(day)) continue;
            if (m.cashEffect()) add(cash,m,m.amount());
            switch (m.component()) {
                case "FEE" -> add(fees,m,m.amount().negate());
                case "DIVIDEND_TAX" -> add(taxes,m,m.amount().negate());
                case "ACCRUED_INTEREST" -> add(interest,m,m.amount());
                case "CASH" -> {
                    switch (m.kind()) {
                        case "ACCOUNT_FEE" -> add(fees,m,m.amount().negate());
                        case "TAX_PAYMENT", "TAX_REFUND" -> add(taxes,m,m.amount().negate());
                        case "BOND_PRINCIPAL_CREDIT" -> add(principal,m,m.amount());
                        case "DIVIDEND", "COUPON" -> {
                            add(credits,m,m.amount());
                            var tax = find(byOperation.get(m.operation()),"DIVIDEND_TAX");
                            if (tax == null || !tax.confirmed()) {
                                reasons.add("payout_breakdown_unconfirmed");
                            } else if (tax.cashEffect()) {
                                add(gross,m,m.amount());
                                add(net,m,m.amount());
                                if (!tax.day().isAfter(day)) add(net,tax,tax.amount());
                            } else {
                                add(gross,m,m.amount());
                                add(gross,tax,tax.amount().negate());
                                add(net,m,m.amount());
                            }
                        }
                        default -> { }
                    }
                }
                default -> { }
            }
        }
        var states = new HashMap<Long,Holding>();
        var tradeDays = new HashMap<InstrumentDay,String>();
        facts.events().forEach(e -> {
            if (e.kind().equals("BUY") || e.kind().equals("SELL")) {
                tradeDays.merge(new InstrumentDay(e.instrument(), e.day()),e.kind(),(a,b) -> a.equals(b) ? a : "MIXED");
            }
        });
        for (var e : facts.events()) {
            if (e.day().isAfter(day)) continue;
            var h = states.computeIfAbsent(e.instrument(), ignored -> new Holding());
            boolean mixed = "MIXED".equals(tradeDays.get(new InstrumentDay(e.instrument(),e.day())));
            h.apply(e,byOperation.getOrDefault(e.operation(),List.of()),base,fx,mixed,reasons);
        }
        var positions = new ArrayList<Position>();
        BigDecimal basis = facts.scope().manual() ? ZERO : null;
        BigDecimal realized = basis;
        for (var instrument : facts.instruments()) {
            var h = states.get(instrument.id());
            if (h == null) continue;
            realized = sum(realized,h.realized);
            if (h.quantity.signum() != 0) {
                basis = sum(basis,h.basis);
                positions.add(new Position(instrument.id(),instrument.ticker(),decimal(h.quantity),decimal(h.basis),
                        decimal(h.nominal),h.nominalCurrency,decimal(h.clean)));
            }
        }
        return new Result(reasons.isEmpty() ? "confirmed" : "partial",List.copyOf(reasons),base.getCode(),day,
                decimal(basis),decimal(realized),decimal(sum(valuation.securities(),negate(basis))),valuation.reason(),firstFactDay,
                List.copyOf(positions),strings(cash),strings(fees),strings(taxes),
                strings(credits),strings(gross),strings(net),strings(interest),strings(principal));
    }

    private record InstrumentDay(long instrument, LocalDate day) {}

    private static final class Holding {
        BigDecimal quantity = ZERO;
        BigDecimal basis = ZERO;
        BigDecimal clean = ZERO;
        BigDecimal realized = ZERO;
        BigDecimal nominal;
        String nominalCurrency;

        void apply(Event e, List<Money> parts, Currency base, ExchangeRateProvider.Book fx, boolean mixed, Set<String> reasons) {
            if (e.nominalAfter() != null) {
                nominal = e.nominalAfter();
                nominalCurrency = e.nominalCurrency();
            }
            if (e.kind().equals("OPENING")) {
                quantity = e.quantity();
                basis = e.adjusted() ? null : convert(e.openingCost(),e.openingCurrency(),e.day(),base,fx);
                clean = null;
                if (quantity.signum() == 0) basis = ZERO;
                if (basis == null) reasons.add("opening_basis_unconfirmed");
                return;
            }
            var before = quantity;
            quantity = quantity.add(e.quantity());
            if (e.kind().equals("AMORTIZATION") || e.kind().equals("REDEMPTION")) {
                basis = quantity.signum() == 0 ? ZERO : null;
                clean = basis;
                realized = null;
                reasons.add("bond_principal_allocation_unapproved");
                return;
            }
            if (mixed || e.adjusted() || quantity.signum() < 0 || before.signum() < 0) {
                basis = quantity.signum() == 0 ? ZERO : null;
                clean = basis;
                realized = null;
                reasons.add(mixed ? "trade_order_unconfirmed" : "position_basis_unconfirmed");
                return;
            }
            var netCash = amount(find(parts,"CASH"),base,fx);
            var fee = find(parts,"FEE");
            if (fee != null && fee.cashEffect()) netCash = sum(netCash,amount(fee,base,fx));
            var accrual = find(parts,"ACCRUED_INTEREST");
            if (e.nominalAfter() != null) {
                var cleanAmount = amount(find(parts,"CASH"),base,fx);
                if (fee != null && !fee.cashEffect()) cleanAmount = sum(cleanAmount,negate(amount(fee,base,fx)));
                if (accrual != null && !accrual.cashEffect()) cleanAmount = sum(cleanAmount,negate(amount(accrual,base,fx)));
                if (e.kind().equals("BUY")) clean = sum(clean,negate(cleanAmount));
                else clean = retain(clean,quantity,before);
                basis = quantity.signum() == 0 ? ZERO : null;
                if (e.kind().equals("SELL")) realized = null;
                reasons.add("bond_pnl_policy_unapproved");
                return;
            }
            if (netCash == null) reasons.add("trade_cash_or_fx_unavailable");
            if (e.kind().equals("BUY")) {
                basis = sum(basis,negate(netCash));
            } else {
                var after = retain(basis,quantity,before);
                var disposed = sum(basis,negate(after));
                realized = sum(realized,sum(netCash,negate(disposed)));
                basis = after;
            }
        }
    }

    private static BigDecimal retain(BigDecimal value,BigDecimal after,BigDecimal before) {
        if (after.signum() == 0) return ZERO;
        return value == null || before.signum() <= 0 ? null : value.multiply(after).divide(before,MC);
    }

    static BigDecimal amount(Money fact, Currency base, ExchangeRateProvider.Book fx) {
        return fact == null || !fact.confirmed() ? null : convert(fact.amount(),fact.currency(),fact.day(),base,fx);
    }

    static BigDecimal convert(BigDecimal amount,String currency,LocalDate day,Currency base,ExchangeRateProvider.Book fx) {
        var from = currency == null ? null : Currency.fromCode(currency);
        return amount == null || from == null ? null : fx.convert(amount,from,base,day);
    }

    static BigDecimal sum(BigDecimal a,BigDecimal b) { return a == null || b == null ? null : a.add(b); }
    private static BigDecimal negate(BigDecimal amount) { return amount == null ? null : amount.negate(); }
    private static Money find(List<Money> parts,String key) {
        return parts.stream().filter(m -> m.component().equals(key)).findFirst().orElse(null);
    }
    private static void add(Map<String,BigDecimal> map,Money m,BigDecimal value) { map.merge(m.currency(),value,BigDecimal::add); }
    static String decimal(BigDecimal n) { return n == null ? null : n.stripTrailingZeros().toPlainString(); }
    static Map<String,String> strings(Map<String,BigDecimal> amounts) {
        var strings = new TreeMap<String,String>();
        amounts.forEach((c,a) -> strings.put(c,decimal(a)));
        return strings;
    }
}
