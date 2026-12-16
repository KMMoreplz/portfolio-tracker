package com.mikhail.telegrambot.config;

import com.mikhail.telegrambot.bot.TelegramApiGateway;
import com.mikhail.telegrambot.bot.TelegramGateway;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;

/**
 * HTTP-клиенты Telegram Bot API: long polling ({@code getUpdates}) с таймаутом
 * ожидания обновлений и отдельный ограниченный по таймауту клиент отправки
 * ({@code sendMessage}), чтобы зависшая отправка не держала поток доставки 40 секунд.
 */
@Configuration
public class TelegramClientConfig {

    private static final Duration SEND_CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration SEND_READ_TIMEOUT = Duration.ofSeconds(5);

    @Bean
    @Primary
    public RestClient telegramRestClient(TelegramProperties properties) {
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(SEND_CONNECT_TIMEOUT);
        // getUpdates — long polling: чтение должно переживать poll-timeout-seconds
        requestFactory.setReadTimeout(Duration.ofSeconds(properties.pollTimeoutSeconds() + 10));
        return RestClient.builder()
                .requestFactory(requestFactory)
                .build();
    }

    @Bean
    public RestClient telegramSendRestClient() {
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(SEND_CONNECT_TIMEOUT);
        requestFactory.setReadTimeout(SEND_READ_TIMEOUT);
        return RestClient.builder()
                .requestFactory(requestFactory)
                .build();
    }

    @Bean
    public TelegramGateway telegramGateway(TelegramProperties properties,
                                           ObjectMapper objectMapper,
                                           @Qualifier("telegramSendRestClient") RestClient telegramSendRestClient) {
        return new TelegramApiGateway(properties, objectMapper, telegramSendRestClient);
    }
}
