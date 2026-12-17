package com.mikhail.portfolio.web;

import com.mikhail.portfolio.service.SettingsService;
import com.mikhail.portfolio.service.TelegramLinkService;
import jakarta.validation.Valid;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import com.mikhail.portfolio.security.SessionUser;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Настройки текущего пользователя: порог алертов на изменение цены
 * и одноразовый код привязки Telegram-бота. Все маршруты защищены веб-сессией.
 */
@RestController
@RequestMapping("/api/settings")
public class SettingsController {

    private final SettingsService settingsService;
    private final TelegramLinkService telegramLinks;

    public SettingsController(SettingsService settingsService, TelegramLinkService telegramLinks) {
        this.settingsService = settingsService;
        this.telegramLinks = telegramLinks;
    }

    @GetMapping
    public SettingsDto get(@AuthenticationPrincipal SessionUser user) {
        return settingsService.get(settingsService.requireUser(PortfolioPrincipal.ownerIdentity(user)));
    }

    @PutMapping
    public SettingsDto update(@AuthenticationPrincipal SessionUser user,
                              @Valid @RequestBody UpdateSettingsRequestDto dto) {
        return settingsService.update(settingsService.requireUser(PortfolioPrincipal.ownerIdentity(user)), dto);
    }

    /** Выдаёт одноразовый код: повторный вызов заменяет прежний код новым. */
    @PostMapping("/telegram/link-code")
    public ResponseEntity<SettingsDto> generateLinkCode(@AuthenticationPrincipal SessionUser principal) {
        var user = settingsService.requireUser(PortfolioPrincipal.ownerIdentity(principal));
        var current = settingsService.get(user);
        var code = telegramLinks.issue(user.getId());
        var dto = new SettingsDto(current.priceAlertThreshold(), code.code(), code.expiresAt(), current.telegramBotUsername());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(dto);
    }

    @PostMapping("/telegram/confirm")
    public ResponseEntity<Void> confirm(@AuthenticationPrincipal SessionUser principal, @Valid @RequestBody Confirmation dto) {
        var user = settingsService.requireUser(PortfolioPrincipal.ownerIdentity(principal));
        try {
            telegramLinks.confirm(user.getId(), dto.code());
        } catch (com.mikhail.portfolio.error.InvalidLinkCodeException ignored) {
            throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.BAD_REQUEST, "Код подтверждения не подходит или истёк");
        }
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    public record Confirmation(@jakarta.validation.constraints.NotBlank
                               @jakarta.validation.constraints.Pattern(regexp = "[0-9]{6}") String code) {
    }
}
