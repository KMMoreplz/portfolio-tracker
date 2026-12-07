package com.mikhail.portfolio.service;

import com.mikhail.common.domain.Currency;
import com.mikhail.common.domain.Transaction;
import com.mikhail.common.domain.TransactionType;
import com.mikhail.common.marketdata.MarketCalendar;
import com.mikhail.common.domain.Security;
import com.mikhail.common.marketdata.BondPrice;
import com.mikhail.common.marketdata.InstrumentIdentity;
import com.mikhail.common.marketdata.MarketDataProvider;
import com.mikhail.common.marketdata.QuoteFreshness;
import com.mikhail.common.marketdata.QuoteObservation;
import com.mikhail.portfolio.error.NoExchangeRateException;
import com.mikhail.portfolio.marketdata.MarketDataClient;
import com.mikhail.portfolio.marketdata.MarketDataClient.CurrentQuote;
import com.mikhail.portfolio.marketdata.MarketDataUnavailableException;
import com.mikhail.portfolio.model.Portfolio;
import com.mikhail.portfolio.model.Position;
import com.mikhail.portfolio.repository.TransactionRepository;
import com.mikhail.portfolio.repository.PositionRepository;
import com.mikhail.portfolio.repository.PriceQuoteRepository;
import com.mikhail.portfolio.repository.SecurityRepository;
import com.mikhail.portfolio.web.MetricsDto;
import com.mikhail.portfolio.web.PositionMetricsDto;
import com.mikhail.portfolio.service.PortfolioService.OwnerIdentity;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashSet;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * Расчёт метрик портфеля.
 *
 * Источник цены позиции — market-data-service. price_quotes сохраняет аудит, но не задаёт текущую цену.
 * Без допустимой котировки себестоимость остаётся доступной отдельно от рыночной оценки.
 * Валюты пересчитываются в базовую валюту портфеля, по неизвестной валюте
 * возвращается понятная ошибка, а не молчаливая подмена.
 */
@Service
public class MetricsService {

    private static final int MONEY_SCALE = 2;
    private static final int PRICE_SCALE = 8;

    private final PortfolioService portfolioService;
    private final PositionRepository positionRepository;
    private final SecurityRepository securityRepository;
    private final PriceQuoteRepository priceQuoteRepository;
    private final TransactionRepository transactionRepository;
    private final MarketDataClient marketDataClient;
    private final Optional<MarketDataProvider> testMarketDataProvider;
    private final ExchangeRateProvider exchangeRateProvider;

    public MetricsService(PortfolioService portfolioService,
                          PositionRepository positionRepository,
                          SecurityRepository securityRepository,
                          PriceQuoteRepository priceQuoteRepository,
                          TransactionRepository transactionRepository,
                          MarketDataClient marketDataClient,
                          Optional<MarketDataProvider> testMarketDataProvider,
                          ExchangeRateProvider exchangeRateProvider) {
        this.portfolioService = portfolioService;
        this.positionRepository = positionRepository;
        this.securityRepository = securityRepository;
        this.priceQuoteRepository = priceQuoteRepository;
        this.transactionRepository = transactionRepository;
        this.marketDataClient = marketDataClient;
        this.testMarketDataProvider = testMarketDataProvider;
        this.exchangeRateProvider = exchangeRateProvider;
    }

    /** readOnly выключено: использованные котировки сохраняются в price_quotes как аудит оценки. */
    @Transactional
    public MetricsDto metrics(OwnerIdentity owner, Long portfolioId) {
        Portfolio portfolio = portfolioService.getById(owner, portfolioId);
        Currency base = requireCurrency(portfolio.getBaseCurrency());

        LocalDate today = LocalDate.now(MarketCalendar.MOSCOW);
        var transactions = LegacyPositionBasis.sorted(transactionRepository.findByPortfolioId(portfolioId, null), today);
        var holdings = positionRepository.findByPortfolioId(portfolioId);
        var dates = new HashSet<LocalDate>();
        var currencies = new HashSet<Currency>();
        dates.add(today);
        holdings.forEach(position -> currencies.add(requireCurrency(position.getCurrency())));
        for (var tx : transactions) {
            if (tx.currency() != base && tx.type() != TransactionType.SELL) {
                dates.add(LegacyPositionBasis.day(tx));
                currencies.add(tx.currency());
            }
        }
        var rates = exchangeRateProvider.load(dates, currencies, base);
        var historicalBasis = LegacyPositionBasis.replay(transactions, base, rates);
        List<Evaluated> evaluated = holdings.stream()
                .map(position -> evaluate(position, base, today, rates, historicalBasis.get(position.getTicker())))
                .sorted(Comparator.comparing(Evaluated::valueInBase, Comparator.nullsLast(Comparator.reverseOrder()))
                        .thenComparing(Evaluated::ticker))
                .toList();

        QuoteFreshness valuationStatus = evaluated.stream().anyMatch(item -> item.valueInBase() == null)
                ? QuoteFreshness.UNAVAILABLE
                : evaluated.stream().anyMatch(item -> item.priceStatus() == QuoteFreshness.STALE)
                        ? QuoteFreshness.STALE : QuoteFreshness.FRESH;
        BigDecimal totalValue = valuationStatus == QuoteFreshness.UNAVAILABLE ? null : sum(evaluated, Evaluated::valueInBase);
        BigDecimal totalCost = sum(evaluated, Evaluated::costInBase);
        BigDecimal profit = totalValue == null || totalCost == null ? null : totalValue.subtract(totalCost);
        BigDecimal profitPercent = profit == null ? null : percent(profit, totalCost);
        BigDecimal dividends = dividendsInBase(transactions, base, rates);

        List<PositionMetricsDto> positions = evaluated.stream()
                .map(item -> item.toDto(totalValue))
                .toList();

        return new MetricsDto(
                portfolioId,
                portfolio.getName(),
                base,
                valuationStatus,
                rounded(totalValue),
                rounded(totalCost),
                rounded(profit),
                profitPercent,
                rounded(dividends),
                positions,
                OffsetDateTime.now());
    }

    private Evaluated evaluate(Position position, Currency base, LocalDate today, ExchangeRateProvider.Book rates,
                               LegacyPositionBasis.State historicalBasis) {
        Currency positionCurrency = requireCurrency(position.getCurrency());
        CurrentQuote current = currentQuote(position)
                .filter(item -> positionCurrency.getCode().equals(item.observation().quote().currency()))
                .orElse(null);

        BigDecimal currentPrice = null;
        String priceSource = null;
        OffsetDateTime priceAsOf = null;
        OffsetDateTime priceCapturedAt = null;
        QuoteFreshness priceStatus = QuoteFreshness.UNAVAILABLE;
        InstrumentIdentity marketInstrument = null;
        BondPrice bondPrice = null;
        if (current != null) {
            var found = current.observation().quote();
            currentPrice = found.price();
            priceSource = found.source();
            priceAsOf = OffsetDateTime.ofInstant(found.quotedAt(), ZoneOffset.UTC);
            priceCapturedAt = OffsetDateTime.ofInstant(current.observation().capturedAt(), ZoneOffset.UTC);
            priceStatus = current.freshness();
            marketInstrument = found.instrument();
            bondPrice = found.bondPrice();
            // Legacy-аудит не хранит компоненты облигационной цены.
            if (marketDataClient.isConfigured() && bondPrice == null) {
                priceQuoteRepository.insertIfAbsent(found);
            }
        }

        BigDecimal value = currentPrice == null ? null : position.getQuantity().multiply(currentPrice)
                .setScale(PRICE_SCALE, RoundingMode.HALF_UP);
        BigDecimal cost = position.getQuantity().multiply(position.getAveragePrice())
                .setScale(PRICE_SCALE, RoundingMode.HALF_UP);
        BigDecimal valueInBase = value == null ? null : rates.convert(value, positionCurrency, base, today);
        if (historicalBasis != null && historicalBasis.ambiguousBasis) cost = null;
        BigDecimal costInBase = cost == null ? null : positionCurrency == base || cost.signum() == 0 ? cost
                : historicalBasis != null && historicalBasis.matchesBasis(position) ? historicalBasis.baseCost : null;
        var valuationFx = valueInBase == null || positionCurrency == base ? null : rates.provenance(positionCurrency, base, today);

        return new Evaluated(position, positionCurrency, currentPrice, priceSource, priceStatus, priceAsOf, priceCapturedAt,
                marketInstrument, bondPrice, value, cost, valueInBase, costInBase, valuationFx);
    }

    private Optional<CurrentQuote> currentQuote(Position position) {
        String ticker = position.getTicker();
        if (!marketDataClient.isConfigured()) {
            return testMarketDataProvider.flatMap(provider -> provider.findQuote(ticker))
                    .map(quote -> new CurrentQuote(new QuoteObservation(quote, Instant.now()), QuoteFreshness.FRESH));
        }
        try {
            return securityRepository.listing(position.getPortfolioId(), ticker).flatMap(binding ->
                    marketDataClient.currentQuote(binding).filter(current -> {
                        var quote = current.observation().quote();
                        return !quote.instrument().isBond() && binding.matches(quote.source(),quote.currency(),quote.instrument());
                    }));
        } catch (MarketDataUnavailableException unavailable) {
            return Optional.empty();
        }
    }

    private BigDecimal dividendsInBase(List<Transaction> transactions, Currency base, ExchangeRateProvider.Book rates) {
        BigDecimal total = BigDecimal.ZERO;
        for (var dividend : transactions) {
            if (dividend.type() != TransactionType.DIVIDEND) continue;
            var converted = rates.convert(dividend.grossAmount(), dividend.currency(), base, LegacyPositionBasis.day(dividend));
            if (converted == null) return null;
            total = total.add(converted);
        }
        return total;
    }

    private Currency requireCurrency(String code) {
        Currency currency = Currency.fromCode(code);
        if (currency == null) {
            throw new NoExchangeRateException(code);
        }
        return currency;
    }

    private static BigDecimal rounded(BigDecimal amount) {
        return amount == null ? null : amount.setScale(MONEY_SCALE, RoundingMode.HALF_UP);
    }

    private static BigDecimal percent(BigDecimal part, BigDecimal whole) {
        if (whole.signum() == 0) {
            return null;
        }
        return part.multiply(BigDecimal.valueOf(100))
                .divide(whole, MONEY_SCALE, RoundingMode.HALF_UP);
    }

    private BigDecimal sum(List<Evaluated> items, java.util.function.Function<Evaluated, BigDecimal> field) {
        BigDecimal total = BigDecimal.ZERO;
        for (var item : items) {
            var amount = field.apply(item);
            if (amount == null) return null;
            total = total.add(amount);
        }
        return total;
    }

    /** Позиция с оценкой в валюте позиции и в базовой валюте портфеля. */
    private record Evaluated(Position position,
                             Currency currency,
                             BigDecimal currentPrice,
                             String priceSource,
                             QuoteFreshness priceStatus,
                             OffsetDateTime priceAsOf,
                             OffsetDateTime priceCapturedAt,
                             InstrumentIdentity marketInstrument,
                             BondPrice bondPrice,
                             BigDecimal value,
                             BigDecimal cost,
                             BigDecimal valueInBase,
                             BigDecimal costInBase,
                             ExchangeRateProvider.FxLegs valuationFx) {

        String ticker() {
            return position.getTicker();
        }

        PositionMetricsDto toDto(BigDecimal totalValue) {
            BigDecimal profit = valueInBase == null || costInBase == null ? null : valueInBase.subtract(costInBase);
            BigDecimal profitPercent = profit == null ? null : percent(profit, costInBase);
            BigDecimal weightPercent = totalValue == null || valueInBase == null
                    ? null : totalValue.signum() == 0 ? BigDecimal.ZERO : percent(valueInBase, totalValue);
            return new PositionMetricsDto(
                    position.getTicker(),
                    position.getInstrumentName(),
                    position.getQuantity(),
                    position.getAveragePrice(),
                    currentPrice,
                    priceSource,
                    priceStatus,
                    priceAsOf,
                    priceCapturedAt,
                    marketInstrument,
                    bondPrice,
                    currency,
                    rounded(value),
                    rounded(cost),
                    rounded(profit),
                    profitPercent,
                    weightPercent,
                    rounded(valueInBase), rounded(costInBase), valuationFx);
        }

    }
}
