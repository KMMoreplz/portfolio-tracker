package com.mikhail.telegrambot.portfolio;

import com.mikhail.common.broker.BrokerPortfolio;
import com.mikhail.telegrambot.db.ChatBinding;
import com.mikhail.telegrambot.error.PortfolioServiceUnavailableException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import com.mikhail.telegrambot.error.TokenExpiredException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import java.net.http.HttpClient;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * REST-клиент portfolio-service: привязка по коду, метрики портфелей,
 * дивидендный календарь и настройки пользователя. Тела ответов читаются
 * как строки и разбираются через {@link JsonNode} — так формат ответа
 * ядра не связывает бота с его DTO.
 */
@Component
public class RestPortfolioClient implements PortfolioClient {

    private final RestClient restClient;
    private final ObjectMapper objectMapper;
    private final boolean workloadConfigured;

    public RestPortfolioClient(
            @Value("${portfolio-service.base-url:http://localhost:8080}") String baseUrl,
            @Value("${e1.telegram.workload-key:${TELEGRAM_WORKLOAD_KEY:}}") String workloadKey,
            ObjectMapper objectMapper) {
        var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
                .followRedirects(HttpClient.Redirect.NEVER).build();
        var requestFactory = new JdkClientHttpRequestFactory(client);
        requestFactory.setReadTimeout(Duration.ofSeconds(5));
        this.restClient = RestClient.builder()
                .baseUrl(baseUrl)
                .defaultHeader("X-Service-Key", workloadKey)
                .requestFactory(requestFactory)
                .build();
        this.objectMapper = objectMapper;
        this.workloadConfigured = !workloadKey.isBlank();
    }

    @Override
    public Optional<PendingLink> propose(String code, long chatId, String proof) {
        try {
            var response = post("/link", Map.of("code", code, "chatId", chatId, "proof", proof));
            if (response.getStatusCode().value() != 202) throw unavailable();
            return Optional.of(readPending(response.getBody()));
        } catch (HttpClientErrorException.Unauthorized | HttpClientErrorException.TooManyRequests e) {
            return Optional.empty();
        } catch (RuntimeException e) {
            throw unavailable();
        }
    }

    @Override
    public Optional<LinkResult> result(long chatId, String proof) {
        try {
            var response = post("/result", Map.of("chatId", chatId, "proof", proof));
            if (response.getStatusCode().value() == 202) return Optional.empty();
            if (response.getStatusCode().value() != 200) throw unavailable();
            return Optional.of(readActive(response.getBody()));
        } catch (HttpClientErrorException.Unauthorized e) {
            throw new TokenExpiredException();
        } catch (RuntimeException e) {
            throw unavailable();
        }
    }

    @Override
    public Optional<Resume> resume(long chatId, String proof) {
        try {
            var response = post("/resume", Map.of("chatId", chatId, "proof", proof));
            return switch (response.getStatusCode().value()) {
                case 202 -> Optional.of(readPending(response.getBody()));
                case 200 -> Optional.of(readActive(response.getBody()));
                default -> throw unavailable();
            };
        } catch (HttpClientErrorException.NotFound e) {
            if (isAbsentAttempt(e.getResponseBodyAsString())) return Optional.empty();
            throw unavailable();
        } catch (RuntimeException e) {
            throw unavailable();
        }
    }

    private boolean isAbsentAttempt(String body) {
        if (body.isBlank()) return false;
        try {
            return "absent".equals(objectMapper.readTree(body).path("state").asText());
        } catch (tools.jackson.core.JacksonException e) {
            return false;
        }
    }

    private PendingLink readPending(String body) {
        JsonNode node = objectMapper.readTree(body);
        String challenge = node.path("confirmationCode").asText();
        if (!challenge.matches("[0-9]{6}")) throw unavailable();
        return new PendingLink(challenge, OffsetDateTime.parse(node.path("expiresAt").asText()));
    }

    private LinkResult readActive(String body) {
        JsonNode node = objectMapper.readTree(body);
        String grant = node.path("token").asText();
        long owner = node.path("userId").asLong();
        String email = node.path("email").asText();
        if (!grant.matches("[0-9a-f]{64}") || owner <= 0 || email.isBlank()) throw unavailable();
        return new LinkResult(owner, email, grant, 0, null);
    }

    @Override
    public void cancel(long chatId, String proof) {
        try {
            if (post("/cancel", Map.of("chatId", chatId, "proof", proof)).getStatusCode().value() != 204) {
                throw unavailable();
            }
        } catch (RuntimeException e) {
            throw unavailable();
        }
    }

    @Override
    public void revoke(ChatBinding binding) {
        try {
            requireWorkload();
            var response = restClient.post().uri("/api/telegram/unlink")
                    .headers(h -> grantHeaders(h, binding)).retrieve().toBodilessEntity();
            if (response.getStatusCode().value() != 204) throw unavailable();
        } catch (TokenExpiredException e) {
            throw e;
        } catch (HttpClientErrorException.Unauthorized | HttpClientErrorException.Forbidden e) {
            throw new TokenExpiredException();
        } catch (RuntimeException e) {
            throw unavailable();
        }
    }

    private ResponseEntity<String> post(String path, Map<String, ?> body) {
        requireWorkload();
        return restClient.post().uri("/api/telegram" + path).contentType(MediaType.APPLICATION_JSON)
                .body(body).retrieve().toEntity(String.class);
    }

    private void requireWorkload() {
        if (!workloadConfigured) throw unavailable();
    }

    private static PortfolioServiceUnavailableException unavailable() {
        return new PortfolioServiceUnavailableException("portfolio-service недоступен или отклонил запрос", null);
    }

    @Override
    public List<PortfolioInfo> listPortfolios(ChatBinding binding) {
        JsonNode array = parseArray(get("/api/telegram/portfolios", binding), "/api/telegram/portfolios");
        List<PortfolioInfo> portfolios = new ArrayList<>();
        for (JsonNode node : array) {
            portfolios.add(new PortfolioInfo(
                    node.path("id").asLong(),
                    node.path("name").asText(),
                    node.path("baseCurrency").asText()));
        }
        return portfolios;
    }

    @Override
    public Optional<PortfolioMetrics> metrics(ChatBinding binding, long portfolioId) {
        JsonNode node = objectMapper.readTree(
                get("/api/telegram/portfolios/" + portfolioId + "/metrics", binding));
        List<PositionValue> positions = new ArrayList<>();
        for (JsonNode position : node.path("positions")) {
            positions.add(new PositionValue(
                    position.path("ticker").asText(),
                    position.path("instrumentName").asText(null),
                    nullableDecimal(position, "valueInBase"),
                    position.path("currency").asText(null),
                    nullableDecimal(position, "profitPercent"),
                    nullableDecimal(position, "weightPercent")));
        }
        return Optional.of(new PortfolioMetrics(
                node.path("portfolioId").asLong(),
                node.path("portfolioName").asText(),
                node.path("baseCurrency").asText(),
                nullableDecimal(node, "totalValue"),
                nullableDecimal(node, "totalCost"),
                nullableDecimal(node, "profit"),
                nullableDecimal(node, "profitPercent"),
                nullableDecimal(node, "dividendsReceived"),
                positions, node.path("valuationStatus").asText(null)));
    }

    @Override
    public DividendCalendar dividendCalendar(ChatBinding binding, long portfolioId) {
        JsonNode node = objectMapper.readTree(
                get("/api/telegram/portfolios/" + portfolioId + "/dividend-calendar", binding));
        List<DividendItem> items = new ArrayList<>();
        for (JsonNode item : node.path("items")) {
            items.add(new DividendItem(
                    item.path("ticker").asText(),
                    item.path("instrumentName").asText(null),
                    localDate(item, "paymentDate"),
                    localDate(item, "exDate"),
                    nullableDecimal(item, "amountPerShare"),
                    item.path("currency").asText(null),
                    nullableDecimal(item, "payout"),
                    nullableDecimal(item, "payoutInBase")));
        }
        return new DividendCalendar(
                node.path("portfolioId").asLong(),
                node.path("baseCurrency").asText(),
                node.path("marketDataAvailable").asBoolean(true),
                items);
    }

    @Override
    public Optional<BigDecimal> priceAlertThreshold(ChatBinding binding) {
        JsonNode node = objectMapper.readTree(get("/api/telegram/settings", binding));
        return Optional.ofNullable(nullableDecimal(node, "priceAlertThreshold"));
    }

    @Override
    public List<LedgerAccountInfo> listLedgerAccounts(ChatBinding binding) {
        JsonNode array = parseArray(get("/api/telegram/ledger-accounts", binding), "/api/telegram/ledger-accounts");
        List<LedgerAccountInfo> accounts = new ArrayList<>();
        for (JsonNode node : array) {
            accounts.add(new LedgerAccountInfo(
                    UUID.fromString(node.path("accountId").asText()),
                    node.path("mode").asText(),
                    localDate(node, "firstFactDay"),
                    node.path("openConflictsCount").asInt(0),
                    nullableText(node, "brokerImportStatus"),
                    nullableText(node, "brokerReconciliationStatus"),node.path("brokerShared").asBoolean(false)));
        }
        return accounts;
    }

    @Override
    public Optional<LedgerAccountView> ledgerSummary(ChatBinding binding, LedgerAccountInfo account) {
        JsonNode node = objectMapper.readTree(
                get("/api/telegram/ledger-accounts/" + account.accountId() + "/summary", binding));
        List<String> reasons = new ArrayList<>();
        for (JsonNode r : node.path("reasons")) {
            if (r.isTextual()) reasons.add(r.asText());
        }
        List<LedgerPosition> positions = new ArrayList<>();
        for (JsonNode position : node.path("positions")) {
            positions.add(new LedgerPosition(nullableText(position, "ticker"), nullableDecimal(position, "quantity")));
        }
        return Optional.of(new LedgerAccountView(
                account,
                node.path("status").asText(),
                node.path("currency").asText("RUB"),
                reasons,
                nullableDecimal(node, "realizedPnl"),
                nullableDecimal(node, "unrealizedPnl"),
                moneyMap(node.path("cash")),
                moneyMap(node.path("payoutCredits")),
                node.path("positions").size(), List.copyOf(positions)));
    }

    @Override
    public Optional<BrokerPortfolio> brokerPortfolio(ChatBinding binding, UUID accountId) {
        var uri = "/api/telegram/ledger-accounts/" + accountId + "/broker-portfolio";
        try {
            var snapshot = objectMapper.readValue(get(uri, binding), BrokerPortfolio.class);
            if (snapshot == null) throw unavailable();
            return Optional.of(snapshot);
        } catch (tools.jackson.core.JacksonException invalid) {
            throw unavailable();
        }
    }

    @Override
    public Optional<LedgerCalendarView> ledgerCalendar(ChatBinding binding, UUID accountId) {
        JsonNode node = objectMapper.readTree(
                get("/api/telegram/ledger-accounts/" + accountId + "/calendar", binding));
        List<LedgerDividendEvent> events = new ArrayList<>();
        for (JsonNode item : node.path("facts")) {
            events.add(new LedgerDividendEvent(
                    "CONFIRMED",
                    nullableText(item, "instrumentTicker"),
                    localDate(item, "cashDate"),
                    nullableDecimal(item, "amount"),
                    nullableText(item, "currency"),
                    nullableText(item, "cashType")));
        }
        for (JsonNode item : node.path("announcements")) {
            events.add(new LedgerDividendEvent(
                    "ANNOUNCED",
                    nullableText(item, "ticker"),
                    localDate(item, "paymentDate"),
                    nullableDecimal(item, "amountPerShare"),
                    nullableText(item, "currency"),
                    nullableText(item, "kind")));
        }
        return Optional.of(new LedgerCalendarView(
                accountId,
                node.path("status").asText(),
                node.path("announcementsAvailable").asBoolean(false),
                events));
    }

    private String get(String uri, ChatBinding binding) {
        try {
            requireWorkload();
            var response = restClient.get().uri(uri).headers(h -> grantHeaders(h, binding))
                    .retrieve().toEntity(String.class);
            if (response.getStatusCode().value() != 200 || response.getBody() == null) throw unavailable();
            return response.getBody();
        } catch (HttpClientErrorException.Unauthorized | HttpClientErrorException.Forbidden e) {
            throw new TokenExpiredException();
        } catch (HttpClientErrorException.NotFound e) {
            throw new PortfolioServiceUnavailableException("portfolio-service: ресурс не найден", null);
        } catch (RestClientException e) {
            throw unavailable();
        }
    }

    private static void grantHeaders(org.springframework.http.HttpHeaders headers, ChatBinding binding) {
        if (binding.token() == null || !binding.token().matches("[0-9a-f]{64}")) throw new TokenExpiredException();
        headers.set("X-Telegram-Chat-Id", Long.toString(binding.chatId()));
        headers.set("X-Telegram-Grant", binding.token());
    }

    private JsonNode parseArray(String body, String uri) {
        JsonNode array = objectMapper.readTree(body);
        if (!array.isArray()) {
            throw new PortfolioServiceUnavailableException(
                    "portfolio-service вернул некорректный ответ (" + uri + ")", null);
        }
        return array;
    }

    private static BigDecimal nullableDecimal(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (value.isNumber()) return value.decimalValue();
        if (value.isTextual() && !value.asText().isBlank()) {
            try { return new BigDecimal(value.asText()); } catch (NumberFormatException ignored) { return null; }
        }
        return null;
    }

    private static String nullableText(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isTextual() && !value.asText().isBlank() ? value.asText() : null;
    }

    private static Map<String, String> moneyMap(JsonNode node) {
        if (!node.isObject()) return Map.of();
        Map<String, String> result = new LinkedHashMap<>();
        node.properties().forEach(entry -> result.put(entry.getKey(), entry.getValue().asText()));
        return result;
    }

    private static LocalDate localDate(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isTextual() && !value.asText().isBlank() ? LocalDate.parse(value.asText()) : null;
    }
}
