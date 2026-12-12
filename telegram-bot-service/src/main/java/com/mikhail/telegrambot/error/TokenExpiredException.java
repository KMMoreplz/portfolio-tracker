package com.mikhail.telegrambot.error;

/** Разрешение чата (grant) не принято portfolio-service (истекло или отозвано) — нужна повторная привязка. */
public class TokenExpiredException extends RuntimeException {

    public TokenExpiredException() {
        super("Токен пользователя не принят portfolio-service");
    }
}
