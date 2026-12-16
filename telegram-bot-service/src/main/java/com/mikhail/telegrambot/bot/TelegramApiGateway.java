package com.mikhail.telegrambot.bot;

import com.mikhail.telegrambot.config.TelegramProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Отправка сообщений через Telegram Bot API (RestClient, без сторонних
 * bot-библиотек). Без сконфигурированного токена сообщения не отправляются —
 * только пишутся в лог, чтобы локальный запуск не ходил в сеть.
 */
public class TelegramApiGateway implements TelegramGateway {

    private static final Logger log = LoggerFactory.getLogger(TelegramApiGateway.class);

    /** Попытки отправки одного сообщения и пауза между ними (с ростом номера попытки). */
    private static final int MAX_SEND_ATTEMPTS = 3;
    private static final long SEND_RETRY_BACKOFF_MS = 500;
    private static final Pattern USERNAME = Pattern.compile("[A-Za-z0-9_]{5,32}");

    private final TelegramProperties properties;
    private final ObjectMapper objectMapper;
    private final RestClient restClient;
    private volatile String cachedUsername;

    public TelegramApiGateway(TelegramProperties properties, ObjectMapper objectMapper, RestClient restClient) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.restClient = restClient;
    }

    @Override
    public void sendMessage(long chatId, String text) {
        if (!properties.tokenConfigured()) {
            log.info("TELEGRAM_BOT_TOKEN не задан — сообщение для чата {} не отправлено: {}", chatId, text);
            return;
        }
        // ретраи на отправку: временный сбой Telegram не должен терять уведомление
        for (int attempt = 1; attempt <= MAX_SEND_ATTEMPTS; attempt++) {
            if (trySend(chatId, text)) {
                return;
            }
            if (attempt < MAX_SEND_ATTEMPTS) {
                try {
                    Thread.sleep(SEND_RETRY_BACKOFF_MS * attempt);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
        log.warn("Telegram не принял сообщение для чата {} после {} попыток", chatId, MAX_SEND_ATTEMPTS);
    }

    @Override public boolean sendPayoutOnce(long chatId,String text) {
        if (!properties.tokenConfigured()) return false;
        try {
            var response=restClient.post().uri(sendMessageUri()).contentType(MediaType.APPLICATION_JSON)
                    .body(objectMapper.writeValueAsString(Map.of("chat_id",chatId,"text",text)))
                    .retrieve().body(String.class);
            return response!=null && objectMapper.readTree(response).path("ok").booleanValue();
        } catch (RestClientException | JacksonException unavailable) {
            log.warn("Telegram payout delivery was not confirmed ({})",unavailable.getClass().getSimpleName());
            return false;
        }
    }

    private boolean trySend(long chatId, String text) {
        try {
            String body = objectMapper.writeValueAsString(Map.of("chat_id", chatId, "text", text));
            restClient.post()
                    .uri(sendMessageUri())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body)
                    .retrieve()
                    .toBodilessEntity();
            log.info("Сообщение доставлено в чат {}", chatId);
            return true;
        } catch (RestClientException e) {
            // в лог не попадают ни текст сообщения, ни URL (в URL — токен)
            log.warn("Попытка отправки в чат {} не удалась ({})", chatId, e.getClass().getSimpleName());
            return false;
        } catch (JacksonException e) {
            log.warn("Не удалось сериализовать сообщение для чата {}", chatId);
            return true; // повтор не поможет
        }
    }

    @Override
    public Optional<String> botUsername() {
        String cached = cachedUsername;
        if (cached != null) return Optional.of(cached);
        if (!properties.tokenConfigured()) return Optional.empty();
        try {
            String response = restClient.get().uri(botMethodUri("getMe")).retrieve().body(String.class);
            if (response == null) return Optional.empty();
            var root = objectMapper.readTree(response);
            if (!root.path("ok").asBoolean(false)) return Optional.empty();
            String username = normalizeUsername(root.path("result").path("username").asText(""));
            if (username == null) return Optional.empty();
            cachedUsername = username;
            return Optional.of(username);
        } catch (RestClientException | JacksonException unavailable) {
            log.debug("Не удалось получить username бота через getMe ({})", unavailable.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    public static String normalizeUsername(String raw) {
        if (raw == null) return null;
        String trimmed = raw.strip();
        if (trimmed.startsWith("@")) trimmed = trimmed.substring(1).strip();
        return USERNAME.matcher(trimmed).matches() ? trimmed : null;
    }

    private URI sendMessageUri() {
        return botMethodUri("sendMessage");
    }

    private URI botMethodUri(String method) {
        return URI.create(properties.apiBaseUrl() + "/bot" + properties.botToken() + "/" + method);
    }
}
