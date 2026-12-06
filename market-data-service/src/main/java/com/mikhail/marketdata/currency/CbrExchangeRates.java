package com.mikhail.marketdata.currency;

import com.mikhail.common.domain.Currency;
import com.mikhail.common.marketdata.FxRate;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.w3c.dom.Element;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;
import org.xml.sax.helpers.DefaultHandler;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.net.HttpURLConnection;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.SequencedMap;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

@Component
public class CbrExchangeRates {
    private static final int MAX_XML_BYTES = 64 * 1024;
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("dd.MM.uuuu")
            .withResolverStyle(ResolverStyle.STRICT);
    private final String baseUrl;
    private static final int MAX_SNAPSHOTS = 512;
    private static final Duration SNAPSHOT_TTL = Duration.ofMinutes(10);
    private final SequencedMap<LocalDate, Snapshot> snapshots = new LinkedHashMap<>(16, 0.75f, true);

    private record Snapshot(Instant expiresAt, List<FxRate> rates) {}
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(8, 8, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(732));

    public CbrExchangeRates(@Value("${market-data.cbr.base-url:}") String baseUrl) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl : baseUrl + "/";
    }

    public List<FxRate> get(Set<LocalDate> dates, Set<Currency> currencies) {
        if ("/".equals(baseUrl) || currencies.isEmpty()) return List.of();
        List<FxRate> result = new ArrayList<>();
        List<Callable<List<FxRate>>> tasks = new ArrayList<>();
        for (LocalDate day : prioritize(dates)) {
            var existing = cached(day);
            if (existing != null) result.addAll(requested(existing.rates(), currencies));
            else tasks.add(() -> requested(daily(day), currencies));
        }
        try {
            for (var future : workers.invokeAll(tasks, 4, TimeUnit.SECONDS)) {
                if (future.isCancelled()) continue;
                try {
                    result.addAll(future.get());
                } catch (ExecutionException unavailable) {
                    // Этот день остаётся пропуском, остальные дни независимы.
                }
            }
            workers.purge();
            return result;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return List.of();
        } catch (RejectedExecutionException overloaded) {
            workers.purge();
            return result;
        }
    }

    private static List<LocalDate> prioritize(Set<LocalDate> dates) {
        var ordered = dates.stream().sorted().toList();
        var priority = new ArrayList<LocalDate>(ordered.size());
        for (int first = 0, last = ordered.size() - 1; first <= last; ) {
            // Value now and cover the earliest cost basis before filling intermediate dates.
            priority.add(ordered.get(last--));
            if (first <= last) priority.add(ordered.get(first++));
        }
        return priority;
    }

    private synchronized Snapshot cached(LocalDate date) {
        Snapshot found = snapshots.get(date);
        if (found != null && !found.expiresAt().isAfter(Instant.now())) {
            snapshots.remove(date);
            return null;
        }
        return found;
    }

    private synchronized void save(LocalDate date, List<FxRate> rates) {
        snapshots.put(date, new Snapshot(Instant.now().plus(SNAPSHOT_TTL), rates));
        if (snapshots.size() > MAX_SNAPSHOTS) snapshots.pollFirstEntry();
    }

    private static List<FxRate> requested(List<FxRate> rates, Set<Currency> currencies) {
        return rates.stream().filter(rate -> currencies.contains(rate.currency())).toList();
    }

    private List<FxRate> daily(LocalDate day) throws Exception {
        var existing = cached(day);
        if (existing != null) return existing.rates();
        // date_req выбирает котировку на запрошенный день; Date в XML — отдельное поле источника.
        String query = DATE.format(day).replace('.', '/');
        var connection = (HttpURLConnection) URI.create(baseUrl + "XML_daily.asp?date_req=" + query).toURL().openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(1500);
        connection.setReadTimeout(1500);
        try {
            if (connection.getResponseCode() != 200) return List.of();
            try (var body = connection.getInputStream()) {
                byte[] xml = body.readNBytes(MAX_XML_BYTES + 1);
                if (xml.length > MAX_XML_BYTES) return List.of();
                var rates = parse(xml, day, java.util.EnumSet.allOf(Currency.class));
                if (!rates.isEmpty()) save(day, rates);
                return rates;
            }
        } finally {
            connection.disconnect();
        }
    }

    static List<FxRate> parse(byte[] xml, LocalDate requested, Set<Currency> currencies) throws Exception {
        var factory = DocumentBuilderFactory.newInstance();
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        var builder = factory.newDocumentBuilder();
        builder.setErrorHandler(new DefaultHandler() {
            @Override public void fatalError(SAXParseException error) throws SAXException { throw error; }
        });
        Element root = builder.parse(new ByteArrayInputStream(xml)).getDocumentElement();
        if (!"ValCurs".equals(root.getTagName())) return List.of();
        LocalDate sourceDate = LocalDate.parse(root.getAttribute("Date"), DATE);
        var rates = new EnumMap<Currency, FxRate>(Currency.class);
        var seen = new HashSet<Currency>();
        for (var node = root.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (!(node instanceof Element rate) || !"Valute".equals(rate.getTagName())) continue;
            Currency currency = Currency.fromCode(text(rate, "CharCode"));
            if (currency == null || !currencies.contains(currency)) continue;
            if (!seen.add(currency)) {
                rates.remove(currency);
                continue;
            }
            try {
                var value = new FxRate(currency, requested, sourceDate, "cbr",
                        decimal(rate, "Nominal"), decimal(rate, "Value"), "CBR_XML_DAILY_DATE_REQ");
                if (value.appliesTo(requested)) rates.put(currency, value);
            } catch (IllegalArgumentException malformed) {
                // Строка без подтверждённых единиц не даёт курса.
            }
        }
        return List.copyOf(rates.values());
    }

    private static BigDecimal decimal(Element node, String name) {
        String value = text(node, name);
        if (!value.matches("[0-9]{1,14}(,[0-9]{1,12})?")) throw new IllegalArgumentException(name);
        return new BigDecimal(value.replace(',', '.'));
    }

    private static String text(Element node, String name) {
        var fields = node.getElementsByTagName(name);
        return fields.getLength() == 1 && fields.item(0).getParentNode() == node
                ? fields.item(0).getTextContent().strip() : "";
    }

    @PreDestroy
    void stop() {
        workers.shutdownNow();
    }
}
