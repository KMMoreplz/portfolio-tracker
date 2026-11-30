package com.mikhail.telegrambot.bot;

/**
 * Обновление Telegram, полученное long polling'ом: идентификатор обновления,
 * идентификатор чата и текст сообщения.
 */
public record BotUpdate(long updateId, long chatId, String text, boolean privateChat) {
    public BotUpdate(long updateId, long chatId, String text) {
        this(updateId, chatId, text, chatId > 0);
    }

    @Override
    public String toString() {
        return "BotUpdate[updateId=" + updateId + ", chatId=" + chatId + ", privateChat=" + privateChat + "]";
    }
}
