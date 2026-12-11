package com.mikhail.marketdata.web;

import com.mikhail.common.marketdata.InstrumentInfo;
import com.mikhail.common.marketdata.VerifiedListing;

import com.mikhail.marketdata.service.QuoteRefreshService;
import com.mikhail.marketdata.service.QuoteService;
import jakarta.servlet.http.HttpServletResponse;
import com.mikhail.marketdata.web.dto.QuoteCandleDto;
import com.mikhail.marketdata.web.dto.QuoteDto;
import com.mikhail.marketdata.web.dto.RefreshResultDto;
import com.mikhail.marketdata.web.dto.TrackTickersRequest;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;

/**
 * Котировки и отслеживаемые тикеры.
 * GET /api/quotes?tickers=... — котировки (fallback на сохранённые при недоступности API),
 * GET /api/quotes/{ticker} — одна котировка, GET /api/quotes/{ticker}/history — исторические свечи.
 */
@RestController
@RequestMapping("/api")
public class QuoteController {

    private static final int DEFAULT_HISTORY_DAYS = 30;

    private final QuoteService quoteService;
    private final QuoteRefreshService quoteRefreshService;

    public QuoteController(QuoteService quoteService, QuoteRefreshService quoteRefreshService) {
        this.quoteService = quoteService;
        this.quoteRefreshService = quoteRefreshService;
    }

    @GetMapping("/instruments/{ticker}")
    public ResponseEntity<InstrumentInfo> instrument(
            @PathVariable String ticker,
            @RequestParam(required = false) String isin) {
        String normalized = TickerFormat.normalize(ticker);
        if (isin != null && !isin.matches("[A-Z]{2}[A-Z0-9]{9}[0-9]")) {
            throw new IllegalArgumentException("Некорректный ISIN");
        }
        return quoteService.getInstrument(normalized, isin)
                .map(ResponseEntity::ok)
                .orElseThrow(() -> new TickerNotFoundException(normalized));
    }

    @GetMapping("/quotes")
    public List<QuoteDto> quotes(
            @RequestParam(name = "tickers", required = false) String tickersParam, HttpServletResponse response) {
        List<String> tickers = parseTickers(tickersParam);
        if (tickers.isEmpty()) {
            return quoteService.trackedQuotes(selection(response));
        }
        return quoteService.getQuotes(tickers);
    }

    @GetMapping("/quotes/{ticker}")
    public ResponseEntity<QuoteDto> quote(@PathVariable String ticker, @RequestParam(required = false) String isin,
                                           @RequestParam java.util.Map<String,String> params) {
        String normalized = TickerFormat.normalize(ticker);
        if (isin != null && !isin.matches("[A-Z]{2}[A-Z0-9]{9}[0-9]")) {
            throw new IllegalArgumentException("Некорректный ISIN");
        }
        var route = route(normalized,isin,params);
        return (route == null ? quoteService.getQuote(normalized, isin) : quoteService.verifiedQuote(route))
                .map(ResponseEntity::ok)
                .orElseThrow(() -> new TickerNotFoundException(normalized));
    }

    @GetMapping("/quotes/{ticker}/history")
    public List<QuoteCandleDto> history(
            @PathVariable String ticker,
            @RequestParam(required = false) String isin,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(defaultValue = "false") boolean forceRefresh,
            @RequestParam java.util.Map<String,String> params) {
        String normalized = TickerFormat.normalize(ticker);
        LocalDate today = LocalDate.now(com.mikhail.common.marketdata.MarketCalendar.MOSCOW);
        LocalDate effectiveTo = to != null ? to : today;
        LocalDate effectiveFrom = from != null ? from : effectiveTo.minusDays(DEFAULT_HISTORY_DAYS - 1L);
        if (effectiveTo.isAfter(today) || effectiveFrom.isBefore(effectiveTo.minusDays(364))
                || effectiveFrom.isAfter(effectiveTo) || isin != null && !isin.matches("[A-Z]{2}[A-Z0-9]{9}[0-9]")) {
            throw new IllegalArgumentException("Некорректный диапазон дат или ISIN");
        }
        return quoteService.getHistory(normalized, isin, effectiveFrom, effectiveTo, route(normalized, isin, params), forceRefresh);
    }

    private VerifiedListing route(String ticker,String isin,java.util.Map<String,String> params) {
        var keys = List.of("venue","source","externalId","tradingClass","kind","currency");
        if (keys.stream().noneMatch(params::containsKey)) return null;
        if (isin==null || !keys.stream().allMatch(k -> params.getOrDefault(k,"").matches("[A-Za-z0-9._-]{1,80}"))
                || !params.get("currency").matches("[A-Z]{3}") || !List.of("share","etf","bond").contains(params.get("kind"))) {
            throw new IllegalArgumentException("Неполный или некорректный листинг");
        }
        return new VerifiedListing(ticker,params.get("venue"),params.get("source"),params.get("externalId"),isin,
                params.get("tradingClass"),params.get("kind"),params.get("currency"));
    }

    @GetMapping("/tickers")
    public List<String> tickers(HttpServletResponse response) {
        return tracked(response);
    }

    @PostMapping("/tickers")
    public ResponseEntity<List<String>> track(@RequestBody TrackTickersRequest request, HttpServletResponse response) {
        if (request.tickers() == null || request.tickers().isEmpty()) {
            throw new IllegalArgumentException("Список тикеров пуст");
        }
        request.tickers().forEach(TickerFormat::normalize);
        request.tickers().stream()
                .map(TickerFormat::normalize)
                .forEach(quoteRefreshService::track);
        return ResponseEntity.status(HttpStatus.CREATED).body(tracked(response));
    }

    @DeleteMapping("/tickers/{ticker}")
    public ResponseEntity<Void> untrack(@PathVariable String ticker) {
        String normalized = TickerFormat.normalize(ticker);
        quoteRefreshService.untrack(normalized);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/refresh")
    public ResponseEntity<RefreshResultDto> refresh(HttpServletResponse response) {
        RefreshResultDto result = quoteRefreshService.refreshAll(selection(response));
        return ResponseEntity.accepted().body(result);
    }

    private List<String> tracked(HttpServletResponse response) {
        return selection(response).tickers();
    }

    private com.mikhail.marketdata.tracking.TrackedUniverseService.Selection selection(HttpServletResponse response) {
        var selection = quoteRefreshService.trackedSelection();
        if (selection.portfolioCoverage() != null) response.setHeader("X-Portfolio-Tracking", selection.portfolioCoverage());
        return selection;
    }

    private List<String> parseTickers(String tickersParam) {
        if (tickersParam == null || tickersParam.isBlank()) {
            return List.of();
        }
        return Arrays.stream(tickersParam.split(","))
                .map(String::trim)
                .filter(value -> !value.isEmpty())
                .map(TickerFormat::normalize)
                .toList();
    }
}
