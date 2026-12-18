package com.mikhail.portfolio.analytics;

import java.time.LocalDate;
import java.util.List;

import com.mikhail.common.broker.BrokerPortfolio;

/**
 * Наружные DTO аналитики выбранного брокерского источника. payload, внешние идентификаторы, ключи и курсор
 * сюда не попадают; денежные величины передаются строками без потери точности.
 */
public final class BrokerAnalyticsModel {
    private BrokerAnalyticsModel() {}

    public record Holding(String ticker, String name, String assetClass, String quantity,
                          String unitPriceRub, String valueRub, String reason) {
    }

    public record Current(String status, String reason, String snapshotAt, String totalRub, String securitiesRub,
                          String sharesRub, String bondsRub, String fundsRub, String freeCashRub, boolean partial,
                          List<Holding> holdings) {}

    public record Flows(String depositsRub, int depositsCount, String withdrawalsRub, int withdrawalsCount,
                        String netInvestedRub, String investedBeforeRub, String investedInPeriodRub) {}

    public record Payouts(String dividendsRub, int dividendsCount, String couponsRub, int couponsCount) {}

    public record Expenses(String taxesRub, int taxesCount, String commissionsRub, int commissionsCount) {}

    public record Result(String profitRub, String profitPercent, String method, String startValueRub, String endValueRub,
                         String dayChangeRub, String dayChangePercent, String dayBasisDate, String reason) {}

    public record Point(LocalDate date, String value, String reason) {}

    public record StructureItem(String ticker, String name, String assetClass, String valueRub, String sharePercent) {}

    public record ClassItem(String assetClass, String valueRub, String sharePercent, String reason) {}

    public record MonthlyPayout(String month, String dividendsRub, String couponsRub) {}

    /**
     * portfolio — тот же снимок брокера, на котором посчитаны все показатели Analytics;
     * карточка состава и расчёт в одном кадре относятся к одному полученному снимку.
     */
    public record Analytics(String status, List<String> reasons, String currency, String zone, String period,
                            LocalDate from, LocalDate to, String priceConvention, String synchronizedAt,
                            Current current, Flows flows, Payouts payouts, Expenses expenses, Result result,
                            List<Point> valueSeries, List<Point> investedSeries, List<Point> profitSeries,
                            List<StructureItem> structure, List<ClassItem> classes,
                            String structureBaseRub, String classesBaseRub,
                            List<MonthlyPayout> monthlyPayouts,
                            LedgerAnalyticsService.Xirr xirr, LedgerAnalyticsService.Benchmark benchmark,
                            BrokerPortfolio portfolio) {}
}
