package com.mikhail.telegrambot.notification;

import com.mikhail.telegrambot.bot.TelegramGateway;
import com.mikhail.telegrambot.config.BotProperties;
import com.mikhail.telegrambot.db.ChatBinding;
import com.mikhail.telegrambot.db.ChatBindingStore;
import com.mikhail.telegrambot.db.SentNotificationStore;
import com.mikhail.telegrambot.error.PortfolioServiceUnavailableException;
import com.mikhail.telegrambot.error.TokenExpiredException;
import com.mikhail.telegrambot.portfolio.DividendCalendar;
import com.mikhail.telegrambot.portfolio.DividendItem;
import com.mikhail.telegrambot.portfolio.PortfolioClient;
import com.mikhail.telegrambot.portfolio.PortfolioInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

/**
 * Дивидендные напоминания в чаты с действующей привязкой.
 *
 * <p>Рассылка идёт только привязанным чатам с включёнными уведомлениями.
 * Данные портфеля и настройки бот читает из portfolio-service по
 * разрешению чата; свои бизнес-данные не хранит.
 * Ошибки backend'а не рвут обработку: чат пропускается с записью в лог.
 */
@Service
public class NotificationService {

    private static final Logger log = LoggerFactory.getLogger(NotificationService.class);
    private static final ZoneId MOSCOW_ZONE = ZoneId.of("Europe/Moscow");

    private final ChatBindingStore bindingStore;
    private final SentNotificationStore sentNotificationStore;
    private final PortfolioClient portfolioClient;
    private final TelegramGateway telegramGateway;
    private final BotProperties botProperties;

    public NotificationService(ChatBindingStore bindingStore,
                               SentNotificationStore sentNotificationStore,
                               PortfolioClient portfolioClient,
                               TelegramGateway telegramGateway,
                               BotProperties botProperties) {
        this.bindingStore = bindingStore;
        this.sentNotificationStore = sentNotificationStore;
        this.portfolioClient = portfolioClient;
        this.telegramGateway = telegramGateway;
        this.botProperties = botProperties;
    }

    /**
     * Напоминания о предстоящих дивидендах: за {@code bot.reminder.lookahead-days}
     * дней до выплаты. Каждое напоминание отправляется чату один раз
     * (журнал sent_notifications).
     *
     * @return количество отправленных напоминаний
     */
    public int sendDividendReminders() {
        LocalDate today = LocalDate.now(MOSCOW_ZONE);
        LocalDate until = today.plusDays(botProperties.reminder().lookaheadDays());
        int delivered = 0;
        for (ChatBinding binding : alertsEnabled()) {
            try {
                List<DividendItem> upcoming = upcomingDividends(binding, today, until);
                List<DividendItem> fresh = new ArrayList<>();
                for (DividendItem item : upcoming) {
                    String key = "DIV:%s:%s".formatted(item.ticker(), item.paymentDate());
                    if (sentNotificationStore.markSent(binding.chatId(), key)) {
                        fresh.add(item);
                    }
                }
                if (!fresh.isEmpty()) {
                    telegramGateway.sendMessage(binding.chatId(),
                            MessageFormatter.dividendReminder(fresh, today));
                    delivered += fresh.size();
                }
            } catch (TokenExpiredException e) {
                log.warn("Чат {}: токен устарел, напоминания о дивидендах пропущены", binding.chatId());
            } catch (PortfolioServiceUnavailableException e) {
                log.warn("Чат {}: portfolio-service недоступен, напоминания о дивидендах пропущены",
                        binding.chatId());
            }
        }
        return delivered;
    }

    /** Дивидендные выплаты по всем портфелям и объявленным выплатам журнала в интервале [today, until]. */
    List<DividendItem> upcomingDividends(ChatBinding binding, LocalDate today, LocalDate until) {
        List<DividendItem> upcoming = new ArrayList<>();
        for (PortfolioInfo portfolio : portfolioClient.listPortfolios(binding)) {
            DividendCalendar calendar = portfolioClient.dividendCalendar(binding, portfolio.id());
            for (DividendItem item : calendar.items()) {
                if (item.paymentDate() != null
                        && !item.paymentDate().isBefore(today)
                        && !item.paymentDate().isAfter(until)) {
                    upcoming.add(item);
                }
            }
        }
        for (PortfolioClient.LedgerAccountInfo account : portfolioClient.listLedgerAccounts(binding)) {
            portfolioClient.ledgerCalendar(binding, account.accountId()).ifPresent(cal -> {
                for (PortfolioClient.LedgerDividendEvent ev : cal.events()) {
                    if ("ANNOUNCED".equals(ev.kind()) && ev.date() != null
                            && !ev.date().isBefore(today) && !ev.date().isAfter(until)) {
                        upcoming.add(new DividendItem(ev.ticker(), null, ev.date(), null,
                                ev.payout(), ev.currency(), null, null));
                    }
                }
            });
        }
        return upcoming;
    }

    private List<ChatBinding> alertsEnabled() {
        return bindingStore.findAll().stream().filter(ChatBinding::alertsEnabled).toList();
    }
}
