package com.mikhail.telegrambot.bot;

import com.mikhail.telegrambot.binding.BindingService;
import com.mikhail.telegrambot.binding.PendingLinkStore;
import com.mikhail.telegrambot.db.ChatBinding;
import com.mikhail.telegrambot.error.PortfolioServiceUnavailableException;
import com.mikhail.telegrambot.error.TokenExpiredException;
import com.mikhail.telegrambot.notification.MessageFormatter;
import com.mikhail.telegrambot.portfolio.DividendCalendar;
import com.mikhail.telegrambot.portfolio.DividendItem;
import com.mikhail.telegrambot.portfolio.LinkResult;
import com.mikhail.telegrambot.portfolio.PortfolioClient;
import com.mikhail.telegrambot.portfolio.PortfolioInfo;
import com.mikhail.telegrambot.portfolio.PortfolioMetrics;
import org.springframework.stereotype.Component;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Команды бота: разбор текста сообщения и формирование ответа.
 * Сетевая отправка ответа — забота {@link UpdatePoller}; здесь только
 * логика и тексты, поэтому класс тестируется без Telegram.
 *
 * <p>Команды /portfolio и /dividends читают данные из portfolio-service
 * по токену привязанного пользователя; при недоступности backend'а
 * пользователь получает вежливое сообщение об ошибке.
 */
@Component
public class CommandHandler {

    private static final String LINK_CODE_PATTERN = "\\d{6}";

    private final BindingService bindingService;
    private final PortfolioClient portfolioClient;

    private static final SecureRandom RANDOM = new SecureRandom();
    private final PendingLinkStore pendingLinks;

    public CommandHandler(BindingService bindingService, PortfolioClient portfolioClient, PendingLinkStore pendingLinks) {
        this.bindingService = bindingService;
        this.portfolioClient = portfolioClient;
        this.pendingLinks = pendingLinks;
    }

    /** @return ответ в чат; null или пустая строка — отвечать нечего */
    public String handle(BotUpdate update) {
        if (!update.privateChat() || update.chatId() <= 0) return null;
        String text = update.text() == null ? "" : update.text().trim();
        if (text.isEmpty()) {
            return null;
        }
        String[] parts = text.split("\\s+");
        String command = normalizeCommand(parts[0]);
        String argument = parts.length > 1 ? parts[1] : null;
        return switch (command) {
            case "/start", "/link" -> start(update.chatId(), argument);
            case "/linkstatus" -> linkStatus(update.chatId());
            case "/help" -> MessageFormatter.help();
            case "/portfolio" -> portfolio(update.chatId());
            case "/dividends" -> dividends(update.chatId());
            case "/alerts" -> alerts(update.chatId(), argument);
            case "/unlink" -> unlink(update.chatId());
            default -> MessageFormatter.unknownCommand();
        };
    }

    /** Убирает суффикс имени бота (/start@MyBot) и приводит к нижнему регистру. */
    private static String normalizeCommand(String token) {
        int atIndex = token.indexOf('@');
        String command = atIndex > 0 ? token.substring(0, atIndex) : token;
        return command.toLowerCase(Locale.ROOT);
    }

    private String start(long chatId, String argument) {
        if (argument == null) {
            return MessageFormatter.startHelp();
        }
        if (!argument.matches(LINK_CODE_PATTERN)) {
            return MessageFormatter.linkUsage();
        }
        try {
            var saved = pendingLinks.find(chatId);
            if (saved.isPresent()) {
                String previousProof = saved.get();
                var resumed = portfolioClient.resume(chatId, previousProof);
                if (resumed.isPresent()) {
                    return switch (resumed.get()) {
                        case PortfolioClient.PendingLink challenge -> confirmationMessage(challenge);
                        case LinkResult active -> {
                            bindConfirmed(chatId, previousProof, active);
                            yield "Чат привязан. Команды: /portfolio, /dividends, /alerts и /unlink.";
                        }
                    };
                }
                pendingLinks.delete(chatId, previousProof);
            }
            byte[] random = new byte[32];
            RANDOM.nextBytes(random);
            String proof = Base64.getUrlEncoder().withoutPadding().encodeToString(random);
            // Persist the recovery proof before making the request so a lost response cannot orphan a pending chat.
            pendingLinks.save(chatId, proof, java.time.OffsetDateTime.now().plusMinutes(15));
            var proposed = portfolioClient.propose(argument, chatId, proof);
            if (proposed.isEmpty()) {
                pendingLinks.delete(chatId, proof);
                return MessageFormatter.linkInvalid();
            }
            var challenge = proposed.get();
            pendingLinks.save(chatId, proof, challenge.expiresAt());
            return confirmationMessage(challenge);
        } catch (TokenExpiredException e) {
            return "Прежняя попытка истекла. Выполните /unlink, затем получите новый код на сайте.";
        } catch (PortfolioServiceUnavailableException e) {
            return MessageFormatter.backendUnavailable();
        }
    }

    private static String confirmationMessage(PortfolioClient.PendingLink challenge) {
        return "Код подтверждения: " + challenge.confirmationCode()
                + "\nВведите его в Настройках на сайте. Затем можно пользоваться ботом.";
    }

    private String portfolio(long chatId) {
        try {
            var binding = activeBinding(chatId);
            if (binding.isEmpty()) return MessageFormatter.notBound();
            List<PortfolioMetrics> metrics = new ArrayList<>();
            var accounts = portfolioClient.listLedgerAccounts(binding.get());
            if (accounts.isEmpty()) {
                for (PortfolioInfo portfolio : portfolioClient.listPortfolios(binding.get())) {
                    portfolioClient.metrics(binding.get(), portfolio.id()).ifPresent(metrics::add);
                }
            }
            List<PortfolioClient.LedgerAccountView> ledgerViews = new ArrayList<>();
            var brokerSections = new ArrayList<String>();
            var sharedAccounts = accounts.stream().filter(a -> "BROKER".equals(a.mode()) && a.brokerShared()).toList();
            var brokerCount = Math.min(3, sharedAccounts.size());
            int charsPerBroker = 1900 / (int) Math.max(1, brokerCount);
            for (var account : sharedAccounts.subList(0,brokerCount)) {
                var heading = "Счёт " + account.accountId().toString().substring(0, 8);
                try {
                    brokerSections.add(MessageFormatter.brokerPositions(heading,
                            portfolioClient.brokerPortfolio(binding.get(), account.accountId()).orElse(null), charsPerBroker));
                } catch (PortfolioServiceUnavailableException unavailable) {
                    brokerSections.add(MessageFormatter.brokerPositions(heading, null, charsPerBroker));
                }
            }
            if (sharedAccounts.size()>brokerCount) brokerSections.add("Остальные брокерские счета доступны на сайте.");
            if (brokerCount==0 && accounts.stream().anyMatch(a -> "BROKER".equals(a.mode()))) {
                brokerSections.add("Брокерский состав недоступен в Telegram. Проверьте подключение и разрешение в настройках сайта.");
            }
            for (var account : accounts) {
                if ("MANUAL".equals(account.mode())) portfolioClient.ledgerSummary(binding.get(), account).ifPresent(ledgerViews::add);
            }
            if (!accounts.isEmpty() && ledgerViews.isEmpty() && brokerSections.isEmpty()) {
                return "Счета журнала доступны, но состав не получен. Проверьте данные на сайте.";
            }
            return MessageFormatter.portfolioWithBrokerSections(metrics, ledgerViews, brokerSections);
        } catch (TokenExpiredException e) {
            return MessageFormatter.tokenExpired();
        } catch (PortfolioServiceUnavailableException e) {
            return MessageFormatter.backendUnavailable();
        }
    }

    private String dividends(long chatId) {
        try {
            var binding = activeBinding(chatId);
            if (binding.isEmpty()) return MessageFormatter.notBound();
            List<DividendItem> items = new ArrayList<>();
            boolean marketDataAvailable = true;
            for (PortfolioInfo portfolio : portfolioClient.listPortfolios(binding.get())) {
                DividendCalendar calendar = portfolioClient.dividendCalendar(binding.get(), portfolio.id());
                // если источник данных по любому портфелю недоступен — ответ честно помечается
                marketDataAvailable = marketDataAvailable && calendar.marketDataAvailable();
                items.addAll(calendar.items());
            }
            List<PortfolioClient.LedgerCalendarView> ledgerCalendars = new ArrayList<>();
            for (PortfolioClient.LedgerAccountInfo account : portfolioClient.listLedgerAccounts(binding.get())) {
                portfolioClient.ledgerCalendar(binding.get(), account.accountId()).ifPresent(ledgerCalendars::add);
            }
            return MessageFormatter.dividendsWithLedger(
                    MessageFormatter.nearest(items, MessageFormatter.maxDividends()),
                    marketDataAvailable,
                    ledgerCalendars);
        } catch (TokenExpiredException e) {
            return MessageFormatter.tokenExpired();
        } catch (PortfolioServiceUnavailableException e) {
            return MessageFormatter.backendUnavailable();
        }
    }

    private String alerts(long chatId, String argument) {
        Boolean enabled = parseAlertsArgument(argument);
        if (enabled == null) {
            return "Использование: /alerts on или /alerts off";
        }
        try {
            var binding = activeBinding(chatId);
            if (binding.isEmpty()) return MessageFormatter.notBound();
            portfolioClient.priceAlertThreshold(binding.get());
            return bindingService.setAlertsEnabled(chatId, enabled)
                    ? MessageFormatter.alertsState(enabled) : MessageFormatter.notBound();
        } catch (TokenExpiredException e) {
            return MessageFormatter.tokenExpired();
        } catch (PortfolioServiceUnavailableException e) {
            return MessageFormatter.backendUnavailable();
        }
    }

    /** @return true/false для on/off; null — аргумент не распознан */
    private static Boolean parseAlertsArgument(String argument) {
        if (argument == null) {
            return null;
        }
        return switch (argument.toLowerCase(Locale.ROOT)) {
            case "on", "включить" -> Boolean.TRUE;
            case "off", "выключить" -> Boolean.FALSE;
            default -> null;
        };
    }

    private String linkStatus(long chatId) {
        try {
            var active = activeBinding(chatId);
            if (active.isPresent()) {
                portfolioClient.priceAlertThreshold(active.get());
                return "Чат привязан. Команды: /portfolio, /dividends, /alerts и /unlink.";
            }
            if (pendingLinks.find(chatId).isPresent()) return "Ожидается подтверждение на сайте.";
            return MessageFormatter.notBound();
        } catch (TokenExpiredException e) {
            return MessageFormatter.tokenExpired();
        } catch (PortfolioServiceUnavailableException e) {
            return MessageFormatter.backendUnavailable();
        }
    }

    // Runs on the same UpdatePoller loop as commands to avoid races against local /unlink.
    public void completeConfirmedLinks() {
        for (long chatId : pendingLinks.dueChats(4)) {
            try {
                pendingLinks.markChecked(chatId);
                activeBinding(chatId);
            } catch (TokenExpiredException ignored) {
                // A gone intent or bad workload identity cannot create a local binding.
            } catch (PortfolioServiceUnavailableException e) {
                return;
            }
        }
    }

    private Optional<ChatBinding> activeBinding(long chatId) {
        var pending = pendingLinks.find(chatId);
        if (pending.isPresent()) {
            var result = portfolioClient.result(chatId, pending.get());
            if (result.isPresent()) {
                return Optional.of(bindConfirmed(chatId, pending.get(), result.get()));
            }
        }
        return bindingService.find(chatId);
    }

    private ChatBinding bindConfirmed(long chatId, String proof, LinkResult active) {
        var binding = bindingService.bind(chatId, active);
        pendingLinks.delete(chatId, proof);
        return binding;
    }

    private String unlink(long chatId) {
        try {
            var pending = pendingLinks.find(chatId);
            var binding = bindingService.find(chatId);
            if (pending.isEmpty() && binding.isEmpty()) return MessageFormatter.unbindNothing();
            if (pending.isPresent()) {
                portfolioClient.cancel(chatId, pending.get());
                pendingLinks.delete(chatId, pending.get());
            }
            if (binding.isPresent()) {
                portfolioClient.revoke(binding.get());
                bindingService.unbind(chatId);
            }
            return MessageFormatter.unbound();
        } catch (TokenExpiredException e) {
            return MessageFormatter.tokenExpired();
        } catch (PortfolioServiceUnavailableException e) {
            return MessageFormatter.backendUnavailable();
        }
    }
}
