package com.mikhail.telegrambot.bot;

import java.util.Optional;

/**
 * Отправка сообщений в Telegram. Единственная точка выхода наружу:
 * вся бизнес-логика уведомлений работает с этим интерфейсом, поэтому
 * тестируется без обращения к Telegram.
 */
public interface TelegramGateway {

    /**
     * Отправляет текст в чат. Реализация без токена ничего не отправляет.
     */
    void sendMessage(long chatId, String text);

    /** Single payout attempt; false also covers an unknown remote outcome. */
    default boolean sendPayoutOnce(long chatId, String text) { return false; }

    /** Публичное имя бота (@username без @) по Bot API getMe, если доступно. */
    default Optional<String> botUsername() { return Optional.empty(); }
}
