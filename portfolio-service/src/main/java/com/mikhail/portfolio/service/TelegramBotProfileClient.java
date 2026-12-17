package com.mikhail.portfolio.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.regex.Pattern;

/**
 * Resolves the public Telegram bot username for settings UI deep-links.
 * Explicit {@code TELEGRAM_BOT_USERNAME} overrides lookup; otherwise queries the internal bot webhook origin.
 */
@Component
public class TelegramBotProfileClient {

    private static final Logger log = LoggerFactory.getLogger(TelegramBotProfileClient.class);
    private static final Pattern USERNAME = Pattern.compile("[A-Za-z0-9_]{5,32}");
    private static final Duration CACHE_TTL = Duration.ofMinutes(5);
    private static final Duration NEGATIVE_TTL = Duration.ofSeconds(15);

    private final String configuredUsername;
    private final String botInfoUrl;
    private final String serviceKey;
    private final RestClient restClient;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    private volatile CachedValue cached;

    @Autowired
    public TelegramBotProfileClient(
            ObjectMapper objectMapper,
            @Value("${app.telegram.bot-username:${TELEGRAM_BOT_USERNAME:}}") String configuredUsername,
            @Value("${notifications.webhook-url:}") String webhookUrl,
            @Value("${e1.telegram.portfolio-events-key:${PORTFOLIO_EVENTS_KEY:}}") String serviceKey) {
        this(objectMapper, configuredUsername, webhookUrl, serviceKey, defaultClient(), Clock.systemUTC());
    }

    TelegramBotProfileClient(ObjectMapper objectMapper, String configuredUsername, String webhookUrl,
                             String serviceKey, RestClient restClient, Clock clock) {
        this.objectMapper = objectMapper;
        this.configuredUsername = normalize(configuredUsername);
        this.botInfoUrl = resolveBotInfoUrl(webhookUrl);
        this.serviceKey = serviceKey == null ? "" : serviceKey;
        this.restClient = restClient;
        this.clock = clock;
    }

    public String botUsername() {
        if (configuredUsername != null) return configuredUsername;
        if (botInfoUrl == null || serviceKey.isBlank()) return null;

        Instant now = clock.instant();
        CachedValue current = cached;
        if (current != null && now.isBefore(current.expiresAt())) {
            return current.username();
        }
        String fetched = fetchRemote();
        cached = new CachedValue(fetched, now.plus(fetched != null ? CACHE_TTL : NEGATIVE_TTL));
        return fetched;
    }

    private String fetchRemote() {
        try {
            String body = restClient.get()
                    .uri(botInfoUrl)
                    .header("X-Service-Key", serviceKey)
                    .retrieve()
                    .body(String.class);
            if (body == null || body.isBlank()) return null;
            JsonNode node = objectMapper.readTree(body);
            return normalize(node.path("username").asText(null));
        } catch (RestClientException | tools.jackson.core.JacksonException unavailable) {
            log.debug("Не удалось запросить username Telegram-бота ({})", unavailable.getClass().getSimpleName());
            return null;
        }
    }

    static String normalize(String raw) {
        if (raw == null) return null;
        String trimmed = raw.strip();
        if (trimmed.startsWith("@")) trimmed = trimmed.substring(1).strip();
        return USERNAME.matcher(trimmed).matches() ? trimmed : null;
    }

    private static String resolveBotInfoUrl(String webhookUrl) {
        if (webhookUrl == null || webhookUrl.isBlank()) return null;
        String trimmed = webhookUrl.strip();
        if (trimmed.endsWith("/")) trimmed = trimmed.substring(0, trimmed.length() - 1);
        if (trimmed.endsWith("/api/events")) return trimmed + "/bot-info";
        int idx = trimmed.indexOf("/api/events");
        if (idx >= 0) return trimmed.substring(0, idx) + "/api/events/bot-info";
        return null;
    }

    private static RestClient defaultClient() {
        SimpleClientHttpRequestFactory rf = new SimpleClientHttpRequestFactory();
        rf.setConnectTimeout(Duration.ofMillis(1000));
        rf.setReadTimeout(Duration.ofMillis(1500));
        return RestClient.builder().requestFactory(rf).build();
    }

    private record CachedValue(String username, Instant expiresAt) {}
}
