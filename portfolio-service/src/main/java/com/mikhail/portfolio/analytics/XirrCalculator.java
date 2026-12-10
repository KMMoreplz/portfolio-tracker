package com.mikhail.portfolio.analytics;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

final class XirrCalculator {
    private static final BigDecimal ONE = BigDecimal.ONE;
    private static final BigDecimal TWO = BigDecimal.TWO;
    private static final MathContext MC = new MathContext(100, RoundingMode.HALF_EVEN);
    private static final MathContext CHECK = new MathContext(70, RoundingMode.HALF_EVEN);
    private static final BigDecimal RATE_TOLERANCE = new BigDecimal("1e-12");
    private static final BigDecimal RESIDUAL_TOLERANCE = new BigDecimal("1e-8");
    private static final BigDecimal MIN_SIGN = new BigDecimal("1e-50");
    private static final List<BigDecimal> ANNUAL_SIGN_PROBES = List.of("0.01","0.1","0.5","1","1.05","1.15","1.25","2","10")
            .stream().map(BigDecimal::new).toList();

    record Root(BigDecimal rate, BigDecimal residual, String reason) {
        static Root unavailable(String reason) { return new Root(null,null,reason); }
    }
    private record Term(int days, BigDecimal amount) {}

    static Root solve(LocalDate anchor, Map<LocalDate,BigDecimal> grouped) {
        var terms = new ArrayList<Term>();
        int changes = 0;
        int lastSign = 0;
        var exactSum = BigDecimal.ZERO;
        int first = -1;
        for (var entry : new TreeMap<>(grouped).entrySet()) {
            var amount = entry.getValue();
            if (amount.signum() == 0) continue;
            if (lastSign != 0 && lastSign != amount.signum()) changes++;
            lastSign = amount.signum();
            int days = Math.toIntExact(ChronoUnit.DAYS.between(anchor,entry.getKey()));
            if (first < 0) first = days;
            terms.add(new Term(days-first, amount));
            exactSum = exactSum.add(amount);
        }
        if (terms.isEmpty()) return Root.unavailable("indeterminate_all_zero");
        if (changes == 0) return Root.unavailable("no_root");
        if (changes > 1) return Root.unavailable(certifiesMultiple(terms) ? "ambiguous_roots" : "root_count_unconfirmed");
        if (exactSum.signum() == 0) return new Root(BigDecimal.ZERO,BigDecimal.ZERO,null);

        // Bisect x=(1+r)^(-1/365). Shift terms to the first nonzero date for sign stability.
        var lo = new BigDecimal("0.9");
        var hi = new BigDecimal("1.09");
        int left = checkedSign(terms,lo);
        int right = checkedSign(terms,hi);
        if (left == 0 || right == 0) return Root.unavailable("numeric_unconfirmed");
        if (left == right) return Root.unavailable("outside_search_window");
        for (int i = 0; i < 200; i++) {
            var x = lo.add(hi).divide(TWO);
            var rate = annual(x);
            var residual = evaluate(terms,x,MC).multiply(x.pow(first,MC),MC);
            if (annual(lo).subtract(annual(hi)).abs().compareTo(RATE_TOLERANCE) <= 0
                    && residual.abs().compareTo(RESIDUAL_TOLERANCE) <= 0) {
                return new Root(rate,residual,null);
            }
            int sign = checkedSign(terms,x);
            if (sign == 0) return Root.unavailable("numeric_unconfirmed");
            if (sign == left) lo = x; else hi = x;
        }
        return Root.unavailable("numeric_unconfirmed");
    }

    private static boolean certifiesMultiple(List<Term> terms) {
        int degree = terms.getLast().days()/365;
        // Exact signs at annual factors. Other patterns are not certified by these probes.
        if (degree > 100 || terms.stream().anyMatch(t -> t.days()%365 != 0)) return false;
        int last = 0;
        int changes = 0;
        for (var factor : ANNUAL_SIGN_PROBES) {
            var exact = BigDecimal.ZERO;
            for (var t : terms) exact = exact.add(t.amount().multiply(factor.pow(degree-t.days()/365)));
            int sign = exact.signum();
            if (sign == 0) continue;
            if (last != 0 && sign != last && ++changes == 2) return true;
            last = sign;
        }
        return false;
    }

    private static int checkedSign(List<Term> terms,BigDecimal x) {
        var precise = evaluate(terms,x,MC);
        return precise.abs().compareTo(MIN_SIGN) <= 0 || precise.signum() != evaluate(terms,x,CHECK).signum()
                ? 0 : precise.signum();
    }

    private static BigDecimal evaluate(List<Term> terms, BigDecimal x, MathContext mc) {
        var sum = BigDecimal.ZERO;
        for (var term : terms) sum = sum.add(term.amount().multiply(x.pow(term.days(),mc),mc),mc);
        return sum;
    }

    private static BigDecimal annual(BigDecimal x) { return ONE.divide(x.pow(365,MC),MC).subtract(ONE); }
}
