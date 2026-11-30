package com.mikhail.telegrambot.binding;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

public interface PendingLinkStore {
    void save(long chatId, String proof, OffsetDateTime expiresAt);
    Optional<String> find(long chatId);
    void delete(long chatId, String proof);
    List<Long> dueChats(int limit);
    void markChecked(long chatId);
}
