package com.mikhail.telegrambot.db;

import com.mikhail.telegrambot.binding.PendingLinkStore;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

@Repository
class JdbcPendingLinkStore implements PendingLinkStore {
    private final JdbcClient jdbc;

    JdbcPendingLinkStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void save(long chatId, String proof, OffsetDateTime expiresAt) {
        jdbc.sql("MERGE INTO pending_links (chat_id, proof, expires_at) KEY (chat_id) VALUES (:chat, :proof, :expires)")
                .param("chat", chatId).param("proof", proof).param("expires", expiresAt).update();
    }

    @Override
    public Optional<String> find(long chatId) {
        return jdbc.sql("SELECT proof FROM pending_links WHERE chat_id = :chat")
                .param("chat", chatId).query(String.class).optional();
    }

    @Override
    public List<Long> dueChats(int limit) {
        return jdbc.sql("""
                SELECT chat_id FROM pending_links
                WHERE expires_at > CURRENT_TIMESTAMP - INTERVAL '1' HOUR
                ORDER BY last_checked NULLS FIRST, chat_id LIMIT :limit
                """).param("limit", limit).query(Long.class).list();
    }

    @Override
    public void markChecked(long chatId) {
        jdbc.sql("UPDATE pending_links SET last_checked = CURRENT_TIMESTAMP WHERE chat_id = :chat")
                .param("chat", chatId).update();
    }

    @Override
    public void delete(long chatId, String proof) {
        jdbc.sql("DELETE FROM pending_links WHERE chat_id = :chat AND proof = :proof")
                .param("chat", chatId).param("proof", proof).update();
    }
}
