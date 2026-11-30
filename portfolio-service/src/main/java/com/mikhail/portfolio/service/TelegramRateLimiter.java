package com.mikhail.portfolio.service;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class TelegramRateLimiter {
    private final JdbcClient jdbc;

    public TelegramRateLimiter(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, noRollbackFor = ResponseStatusException.class)
    public void proposal(long chatId) {
        attempt("proposal:all", 120);
        attempt("proposal:" + chatId, 5);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, noRollbackFor = ResponseStatusException.class)
    public void confirmation(long userId) {
        attempt("confirm:" + userId, 5);
    }

    private void attempt(String actor, int maxAttempts) {
        boolean allowed = jdbc.sql("""
                INSERT INTO telegram_rate_limit (actor, window_start, attempts)
                VALUES (:actor, floor(EXTRACT(EPOCH FROM clock_timestamp()))::bigint, 1)
                ON CONFLICT (actor) DO UPDATE SET
                    attempts = CASE WHEN telegram_rate_limit.window_start > EXCLUDED.window_start - 900
                        THEN telegram_rate_limit.attempts + 1 ELSE 1 END,
                    window_start = CASE WHEN telegram_rate_limit.window_start > EXCLUDED.window_start - 900
                        THEN telegram_rate_limit.window_start ELSE EXCLUDED.window_start END
                WHERE telegram_rate_limit.window_start <= EXCLUDED.window_start - 900
                    OR telegram_rate_limit.attempts < :limit
                RETURNING attempts
                """).param("actor", actor).param("limit", maxAttempts).query(Integer.class).optional().isPresent();
        if (!allowed) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Слишком много попыток привязки");
    }
}
