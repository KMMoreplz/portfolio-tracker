package com.mikhail.telegrambot.portfolio;

import com.mikhail.common.broker.BrokerPortfolio;
import com.mikhail.telegrambot.db.ChatBinding;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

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

    default List<LedgerAccountInfo> listLedgerAccounts(ChatBinding binding) {
        return List.of();
    }

    default Optional<LedgerAccountView> ledgerSummary(ChatBinding binding, LedgerAccountInfo account) {
        return Optional.empty();
    }

    default Optional<BrokerPortfolio> brokerPortfolio(ChatBinding binding, UUID accountId) {
        return Optional.empty();
    }

    default Optional<LedgerCalendarView> ledgerCalendar(ChatBinding binding, UUID accountId) {
        return Optional.empty();
    }

    sealed interface Resume permits PendingLink, LinkResult {}

    record PendingLink(String confirmationCode, OffsetDateTime expiresAt) implements Resume {
        @Override public String toString() { return "PendingLink[redacted]"; }
    }

    record LedgerAccountInfo(UUID accountId, String mode, LocalDate firstFactDay, int openConflictsCount,
                             String brokerImportStatus, String brokerReconciliationStatus, boolean brokerShared) {
        public LedgerAccountInfo(UUID accountId, String mode, LocalDate firstFactDay, int openConflictsCount,
                                 String brokerImportStatus, String brokerReconciliationStatus) {
            this(accountId,mode,firstFactDay,openConflictsCount,brokerImportStatus,brokerReconciliationStatus,false);
        }
    }

    record LedgerPosition(String ticker, BigDecimal quantity) {}

    record LedgerAccountView(LedgerAccountInfo account, String status, String currency, List<String> reasons,
                             BigDecimal realizedPnl, BigDecimal unrealizedPnl, Map<String, String> cash,
                             Map<String, String> payoutCredits, int positionsCount, List<LedgerPosition> positions) {
        public LedgerAccountView(LedgerAccountInfo account, String status, String currency, List<String> reasons,
                                 BigDecimal realizedPnl, BigDecimal unrealizedPnl, Map<String, String> cash,
                                 Map<String, String> payoutCredits, int positionsCount) {
            this(account, status, currency, reasons, realizedPnl, unrealizedPnl, cash, payoutCredits, positionsCount, List.of());
        }
    }

    record LedgerDividendEvent(String kind, String ticker, LocalDate date, BigDecimal payout,
                               String currency, String status) {}

    record LedgerCalendarView(UUID accountId, String status, boolean announcementsAvailable,
                              List<LedgerDividendEvent> events) {}
}
