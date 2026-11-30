package com.mikhail.portfolio.service;

import com.mikhail.portfolio.error.InvalidCredentialsException;
import com.mikhail.portfolio.model.User;
import com.mikhail.portfolio.model.UserSettings;
import com.mikhail.portfolio.repository.UserRepository;
import com.mikhail.portfolio.repository.UserSettingsRepository;
import com.mikhail.portfolio.service.PortfolioService.OwnerIdentity;
import com.mikhail.portfolio.web.SettingsDto;
import com.mikhail.portfolio.web.UpdateSettingsRequestDto;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class SettingsService {

    private final UserSettingsRepository settings;
    private final UserRepository users;

    public SettingsService(UserSettingsRepository settings, UserRepository users) {
        this.settings = settings;
        this.users = users;
    }

    @Transactional(readOnly = true)
    public SettingsDto get(User user) {
        return new SettingsDto(settings.findByUserId(user.getId())
                .map(UserSettings::priceAlertThreshold).orElse(null), null, null);
    }

    @Transactional
    public SettingsDto update(User user, UpdateSettingsRequestDto dto) {
        settings.saveThreshold(user.getId(), dto.priceAlertThreshold());
        return get(user);
    }

    public User requireUser(OwnerIdentity identity) {
        return users.findById(identity.userId())
                .filter(user -> user.getEmail().equals(identity.subject()))
                .orElseThrow(InvalidCredentialsException::new);
    }
}
