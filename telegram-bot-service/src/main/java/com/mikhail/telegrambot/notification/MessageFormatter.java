package com.mikhail.telegrambot.notification;

import com.mikhail.common.broker.BrokerPortfolio;
import com.mikhail.telegrambot.portfolio.DividendItem;
import com.mikhail.telegrambot.portfolio.PortfolioClient.LedgerAccountView;
import com.mikhail.telegrambot.portfolio.PortfolioClient.LedgerCalendarView;
import com.mikhail.telegrambot.portfolio.PortfolioClient.LedgerDividendEvent;
import com.mikhail.telegrambot.portfolio.PortfolioMetrics;
import com.mikhail.telegrambot.portfolio.PositionValue;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Тексты сообщений бота. Чистая функциональная часть без зависимостей —
 * проверяется тестами напрямую.
 */
public final class MessageFormatter {

    private static final DateTimeFormatter DATE_FORMAT = DateTimeFormatter.ofPattern("dd.MM.yyyy");
    private static final int TOP_POSITIONS = 5;
    private static final int MAX_DIVIDENDS = 10;

    private MessageFormatter() {
    }

    /** Подсказка по командам — /help и /start без кода. */
    public static String help() {
        return """
                Команды:
                /start <код> (или /link <код>) — привязать чат к аккаунту (код — в веб-приложении, Настройки → «Привязать Telegram»)
                /linkstatus — проверить, подтверждена ли привязка на сайте
                /portfolio — сводка портфеля: стоимость, P&L, крупнейшие позиции
                /dividends — ближайшие дивидендные выплаты
                /alerts on|off — включить или выключить уведомления
                /unlink — отвязать чат от аккаунта
                /help — эта подсказка

                Уведомления: напоминания о предстоящих дивидендах.""";
    }

    /** Ответ на /start без кода: как получить код привязки. */
    public static String startHelp() {
        return "Привет! Чтобы привязать чат к аккаунту, получите код в веб-приложении "
                + "(Настройки → «Привязать Telegram») и отправьте /start <код>.\n\n" + help();
    }

    public static String bound(String email, BigDecimal threshold) {
        String thresholdText = threshold == null ? "5% (по умолчанию)" : formatPercent(threshold) + "%";
        return "Чат привязан к аккаунту " + email + ".\n"
                + "Уведомления включены; порог алерта на изменение цены: " + thresholdText + ".\n"
                + "Изменить порог или отключить уведомления можно в веб-приложении или командой /alerts off.";
    }

    public static String linkInvalid() {
        return "Код привязки не подошёл: он одноразовый и действует 15 минут. "
                + "Получите новый код в веб-приложении и отправьте /start <код>.";
    }

    public static String linkUsage() {
        return "Использование: /start <код> — код из веб-приложения (шесть цифр).";
    }

    public static String unbound() {
        return "Чат отвязан от аккаунта, уведомления остановлены.";
    }

    public static String unbindNothing() {
        return "Чат и не был привязан к аккаунту.";
    }

    public static String notBound() {
        return "Чат не привязан к аккаунту. Получите код в веб-приложении "
                + "(Настройки → «Привязать Telegram») и отправьте /start <код>.";
    }

    public static String alertsState(boolean enabled) {
        return enabled ? "Уведомления включены." : "Уведомления выключены.";
    }

    /** Сводка портфеля: общая стоимость, P&L и топ позиций по стоимости. */
    public static String portfolioSummary(List<PortfolioMetrics> portfolios) {
        if (portfolios.isEmpty()) {
            return "Портфелей пока нет — создайте их в веб-приложении.";
        }
        String currency = portfolios.getFirst().baseCurrency();
        boolean full = portfolios.stream().allMatch(item -> item.totalValue() != null && item.profit() != null
                && !"UNAVAILABLE".equals(item.valuationStatus()));
        boolean stale = portfolios.stream().anyMatch(item -> "STALE".equals(item.valuationStatus()));
        boolean commonCurrency = portfolios.stream().allMatch(item -> currency.equals(item.baseCurrency()));
        BigDecimal totalValue = full && commonCurrency ? portfolios.stream().map(PortfolioMetrics::totalValue)
                .reduce(BigDecimal.ZERO, BigDecimal::add) : null;
        BigDecimal totalProfit = full && commonCurrency ? portfolios.stream().map(PortfolioMetrics::profit)
                .reduce(BigDecimal.ZERO, BigDecimal::add) : null;

        StringBuilder text = new StringBuilder("Сводка портфеля\n")
                .append("Стоимость: ").append(formatAmount(totalValue))
                .append(totalValue == null ? "" : " " + currency).append('\n')
                .append("Результат (P&L): ").append(formatSigned(totalProfit))
                .append(totalProfit == null ? "" : " " + currency);
        if (!full) text.append("\nРыночный итог недоступен: неполная оценка.");
        if (!commonCurrency) text.append("\nИтоги не суммируются: разные базовые валюты.");
        if (stale) text.append("\nВ оценке есть устаревшие котировки.");

        List<PositionValue> allPositions = new ArrayList<>();
        for (PortfolioMetrics portfolio : portfolios) {
            text.append('\n').append("— «").append(portfolio.portfolioName()).append("»: ")
                    .append(formatAmount(portfolio.totalValue())).append(' ').append(portfolio.baseCurrency())
                    .append(", P&L ").append(formatSigned(portfolio.profit()));
            if (portfolio.profitPercent() != null) {
                text.append(" (").append(formatSigned(portfolio.profitPercent())).append("%)");
            }
            if (commonCurrency) portfolio.positions().stream().filter(item -> item.valueInBase() != null)
                    .forEach(allPositions::add);
        }

        allPositions.sort(Comparator.comparing(
                (PositionValue p) -> p.valueInBase() == null ? BigDecimal.ZERO : p.valueInBase(),
                Comparator.reverseOrder()));
        if (!allPositions.isEmpty()) {
            text.append("\n\nКрупнейшие позиции:");
            for (PositionValue position : allPositions.stream().limit(TOP_POSITIONS).toList()) {
                text.append('\n').append("• ").append(position.ticker());
                if (position.instrumentName() != null && !position.instrumentName().isBlank()) {
                    text.append(" — ").append(position.instrumentName());
                }
                text.append(": ").append(formatAmount(position.valueInBase())).append(' ').append(currency);
                if (position.weightPercent() != null) {
                    text.append(" (").append(formatPercent(position.weightPercent())).append("% портфеля)");
                }
            }
        }
        return text.toString();
    }

    /** Сводка портфелей и счетов единого журнала (раздельно, без смешивания итогов). */
    public static String portfolioSummaryWithLedger(List<PortfolioMetrics> portfolios,
                                                    List<LedgerAccountView> ledgerAccounts) {
        if (ledgerAccounts == null || ledgerAccounts.isEmpty()) {
            return portfolioSummary(portfolios);
        }
        StringBuilder text = new StringBuilder();
        if (!portfolios.isEmpty()) {
            text.append(portfolioSummary(portfolios)).append("\n\n");
        }
        text.append("Счета единого журнала:");
        for (LedgerAccountView view : ledgerAccounts) {
            var acc = view.account();
            String shortId = acc.accountId().toString().substring(0, 8);
            if (text.length() > 1500) return text.append("\nПродолжение на сайте.").toString();
            text.append("\n— ").append("MANUAL".equals(acc.mode()) ? "Ручной" : "Брокерский")
                    .append(" счёт ").append(shortId);
            if (acc.firstFactDay() != null) {
                text.append(" (с ").append(acc.firstFactDay().format(DATE_FORMAT)).append(')');
            }
            if (!"confirmed".equalsIgnoreCase(view.status()) || !view.reasons().isEmpty()) {
                text.append(": период частично/не подтверждён");
            } else {
                text.append(": подтверждён");
            }
            String cashText = formatMoneyMap(view.cash());
            if (!cashText.isBlank()) {
                text.append(" · деньги ").append(cashText);
            }
            if (view.realizedPnl() != null || view.unrealizedPnl() != null) {
                text.append(" · реал. ").append(formatSigned(view.realizedPnl()))
                        .append(" / нереал. ").append(formatSigned(view.unrealizedPnl()))
                        .append(' ').append(view.currency());
            }
            if (acc.brokerImportStatus() != null || acc.brokerReconciliationStatus() != null) {
                text.append(" · импорт: ").append(acc.brokerImportStatus() == null ? "—" : acc.brokerImportStatus())
                        .append(", сверка: ").append(acc.brokerReconciliationStatus() == null ? "—" : acc.brokerReconciliationStatus());
            }
            if (acc.openConflictsCount() > 0) {
                text.append(" · открытых конфликтов: ").append(acc.openConflictsCount());
            }
            if ("MANUAL".equals(acc.mode())) {
                if (view.positions().isEmpty()) {
                    text.append(view.reasons().isEmpty() && "confirmed".equalsIgnoreCase(view.status())
                            ? "\nОткрытых позиций нет." : "\nСостав не подтверждён.");
                }
                for (var position : view.positions()) {
                    String row = "\n• " + (position.ticker() == null ? "Код не получен" : position.ticker())
                            + " — " + (position.quantity() == null ? "количество неизвестно" : position.quantity().toPlainString());
                    if (text.length() + row.length() > 1800) return text.append("\nПродолжение на сайте.").toString();
                    text.append(row);
                }
            }
        }
        return text.toString();
    }

    public static String brokerPositions(String account, BrokerPortfolio snapshot, int maxLength) {
        var text = new StringBuilder(account);
        if (snapshot == null) return text.append(": состав недоступен в Telegram. Проверьте подключение на сайте.").toString();
        text.append(" · получено ").append(snapshot.receivedAt());
        if (snapshot.positions().isEmpty()) return text.append("\nБрокер не вернул открытых позиций.").toString();
        String overflow = "\nВсего позиций: " + snapshot.positions().size() + ". Полный состав — на сайте.";
        for (var position : snapshot.positions()) {
            String label = position.ticker() != null ? position.ticker() : position.instrumentId();
            String row = "\n• " + (label == null ? "Код не получен" : label)
                    + " — " + (position.quantity() == null ? "количество неизвестно" : position.quantity());
            if (text.length() + row.length() + overflow.length() > maxLength) return text.append(overflow).toString();
            text.append(row);
        }
        return text.toString();
    }

    public static String portfolioWithBrokerSections(List<PortfolioMetrics> portfolios, List<LedgerAccountView> ledger,
                                                     List<String> brokerSections) {
        if (brokerSections.isEmpty()) return portfolioSummaryWithLedger(portfolios, ledger);
        var text = "Текущий состав по данным Т-Инвестиций (не журнал):\n" + String.join("\n\n", brokerSections);
        if (!portfolios.isEmpty() || !ledger.isEmpty()) {
            var combined = text + "\n\n" + portfolioSummaryWithLedger(portfolios, ledger);
            return combined.length() <= 4000 ? combined : text + "\n\nСводка журнала доступна на сайте.";
        }
        return text;
    }

    /** Ближайшие дивидендные выплаты; unavailable — источник данных недоступен. */
    public static String dividends(List<DividendItem> items, boolean marketDataAvailable) {
        if (!marketDataAvailable) {
            return "Данные о дивидендах временно недоступны, попробуйте позже.";
        }
        if (items.isEmpty()) {
            return "Ближайших дивидендных выплат нет.";
        }
        StringBuilder text = new StringBuilder("Ближайшие дивиденды:");
        for (DividendItem item : items) {
            text.append('\n').append("• ").append(item.ticker());
            if (item.paymentDate() != null) {
                text.append(" — ").append(item.paymentDate().format(DATE_FORMAT));
            }
            if (item.payout() != null) {
                text.append(": ").append(formatAmount(item.payout())).append(' ').append(item.currency());
            } else if (item.amountPerShare() != null) {
                text.append(": ").append(formatAmount(item.amountPerShare()))
                        .append(' ').append(item.currency()).append(" на бумагу");
            }
        }
        return text.toString();
    }

    /** Ближайшие дивиденды и подтверждённые/объявленные выплаты счетов единого журнала. */
    public static String dividendsWithLedger(List<DividendItem> items,
                                             boolean marketDataAvailable,
                                             List<LedgerCalendarView> ledgerCalendars) {
        if (ledgerCalendars == null || ledgerCalendars.isEmpty()) {
            return dividends(items, marketDataAvailable);
        }
        StringBuilder text = new StringBuilder();
        if (!items.isEmpty() || !marketDataAvailable) {
            text.append(dividends(items, marketDataAvailable)).append("\n\n");
        }
        text.append("Выплаты по счетам журнала:");
        boolean partial = ledgerCalendars.stream().anyMatch(c -> "partial_history".equals(c.status()) || !c.announcementsAvailable());
        if (partial) {
            text.append("\nПо части счетов история или объявления неполны (показаны только подтверждённые записи).");
        }
        List<LedgerDividendEvent> events = ledgerCalendars.stream()
                .flatMap(c -> c.events().stream())
                .sorted(Comparator.comparing(LedgerDividendEvent::date, Comparator.nullsLast(Comparator.naturalOrder())))
                .limit(MAX_DIVIDENDS)
                .toList();
        if (events.isEmpty()) {
            text.append("\nБлижайших или зачисленных выплат по журналу нет.");
        } else {
            for (LedgerDividendEvent ev : events) {
                text.append("\n• ").append(ev.ticker() == null ? "—" : ev.ticker());
                if (ev.date() != null) text.append(" — ").append(ev.date().format(DATE_FORMAT));
                if (ev.payout() != null) {
                    text.append(": ").append(formatAmount(ev.payout()));
                    if (ev.currency() != null) text.append(' ').append(ev.currency());
                }
                text.append(" (").append("ANNOUNCED".equals(ev.kind()) ? "объявлено" : "зачислено").append(')');
            }
        }
        return text.toString();
    }

    private static String formatMoneyMap(Map<String, String> values) {
        if (values == null || values.isEmpty()) return "";
        return values.entrySet().stream()
                .map(e -> e.getValue() + " " + e.getKey())
                .collect(Collectors.joining(", "));
    }

    /** Список дивидендов для одной сводки — не больше {@value #MAX_DIVIDENDS} строк. */
    public static List<DividendItem> nearest(List<DividendItem> items, int limit) {
        return items.stream()
                .sorted(Comparator.comparing(DividendItem::paymentDate,
                        Comparator.nullsLast(Comparator.naturalOrder())))
                .limit(limit)
                .toList();
    }

    public static int maxDividends() {
        return MAX_DIVIDENDS;
    }

    /** Уведомление об изменении цены больше порога. */
    public static String priceAlert(PriceAlertEvent event, BigDecimal threshold) {
        String direction = event.changePercent() != null && event.changePercent().signum() < 0
                ? "упала" : "выросла";
        StringBuilder text = new StringBuilder(event.ticker()).append(": цена ").append(direction);
        if (event.changePercent() != null) {
            text.append(" на ").append(formatPercent(event.changePercent().abs())).append('%');
        }
        if (event.previousPrice() != null && event.newPrice() != null) {
            text.append(" (").append(formatAmount(event.previousPrice()))
                    .append(" → ").append(formatAmount(event.newPrice()));
            if (event.currency() != null) {
                text.append(' ').append(event.currency());
            }
            text.append(')');
        }
        text.append("\nПорог алерта: ").append(formatPercent(threshold)).append('%');
        return text.toString();
    }

    /** Напоминание о предстоящих дивидендах. */
    public static String dividendReminder(List<DividendItem> items, LocalDate today) {
        StringBuilder text = new StringBuilder("Напоминание о дивидендах (ближайшие дни):");
        for (DividendItem item : items) {
            text.append('\n').append("• ").append(item.ticker());
            if (item.paymentDate() != null) {
                long days = today.until(item.paymentDate()).getDays();
                text.append(" — выплата ").append(item.paymentDate().format(DATE_FORMAT));
                if (days == 0) {
                    text.append(" (сегодня)");
                } else if (days == 1) {
                    text.append(" (завтра)");
                } else {
                    text.append(" (через ").append(days).append(" дн.)");
                }
            }
            if (item.payout() != null) {
                text.append(": ").append(formatAmount(item.payout())).append(' ').append(item.currency());
            }
        }
        return text.toString();
    }

    /** Текст уведомления о событии портфеля. */
    public static String formatEvent(PortfolioEvent event) {
        return switch (event.eventType()) {
            case PORTFOLIO_CREATED -> "Портфель #%d создан".formatted(event.portfolioId());
            case PORTFOLIO_DELETED -> "Портфель #%d удалён".formatted(event.portfolioId());
            case POSITION_CREATED -> "Портфель #%d: добавлена позиция %s%s"
                    .formatted(event.portfolioId(), event.ticker(), positionDetails(event));
            case POSITION_UPDATED -> "Портфель #%d: обновлена позиция %s%s"
                    .formatted(event.portfolioId(), event.ticker(), positionDetails(event));
            case POSITION_DELETED -> "Портфель #%d: удалена позиция %s"
                    .formatted(event.portfolioId(), event.ticker());
        };
    }

    public static String backendUnavailable() {
        return "Сервис портфелей временно недоступен, попробуйте позже.";
    }

    public static String tokenExpired() {
        return "Связь с аккаунтом устарела. Получите новый код в веб-приложении "
                + "(Настройки → «Привязать Telegram») и отправьте /start <код>.";
    }

    public static String unknownCommand() {
        return "Неизвестная команда. Отправьте /help — список команд.";
    }

    /** Сумма без хвостовых нулей: NUMERIC(20,8) приходит как 10.00000000. */
    public static String formatAmount(BigDecimal amount) {
        if (amount == null) {
            return "—";
        }
        return amount.stripTrailingZeros().toPlainString();
    }

    /** Число со знаком: +55 / -3.2. */
    public static String formatSigned(BigDecimal amount) {
        if (amount == null) {
            return "—";
        }
        String value = formatAmount(amount);
        return amount.signum() > 0 ? "+" + value : value;
    }

    /** Проценты без хвостовых нулей: 5.00 → 5. */
    public static String formatPercent(BigDecimal percent) {
        return formatAmount(percent);
    }

    private static String positionDetails(PortfolioEvent event) {
        StringBuilder details = new StringBuilder();
        if (event.quantity() != null) {
            details.append(": ").append(formatAmount(event.quantity())).append(" шт.");
        }
        if (event.averagePrice() != null) {
            details.append(" по ").append(formatAmount(event.averagePrice()));
            if (event.currency() != null) {
                details.append(' ').append(event.currency());
            }
        }
        return details.toString();
    }
}
