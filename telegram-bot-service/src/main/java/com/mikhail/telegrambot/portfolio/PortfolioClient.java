package com.mikhail.telegrambot.portfolio;

import com.mikhail.telegrambot.db.ChatBinding;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

/** Internal workload calls; every account read also requires an active chat grant. */
public interface PortfolioClient {
    Optional<PendingLink> propose(String code, long chatId, String proof);
    Optional<LinkResult> result(long chatId, String proof);
    Optional<Resume> resume(long chatId, String proof);
    void revoke(ChatBinding binding);
    void cancel(long chatId, String proof);
    List<PortfolioInfo> listPortfolios(ChatBinding binding);
    Optional<PortfolioMetrics> metrics(ChatBinding binding, long portfolioId);
    DividendCalendar dividendCalendar(ChatBinding binding, long portfolioId);
    Optional<BigDecimal> priceAlertThreshold(ChatBinding binding);

    sealed interface Resume permits PendingLink, LinkResult {}

    record PendingLink(String confirmationCode, OffsetDateTime expiresAt) implements Resume {
        @Override public String toString() { return "PendingLink[redacted]"; }
    }
}
