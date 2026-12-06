package com.mikhail.portfolio;

import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Testcontainers
class ProfileStartupTest {
    @Container
    static final PostgreSQLContainer<?> DB = new PostgreSQLContainer<>("postgres:17-alpine")
            .withDatabaseName("portfolio_prod");

    @Test
    void omittedProfileIsRejected() {
        rejects("", "spring.profiles.active", "select exactly one", null);
    }

    @Test
    void mixedProfilesAreRejected() {
        rejects("prod,test", "spring.profiles.active", "select exactly one", null);
    }

    @Test
    void prodDoesNotFallBackToBuiltInTelegramKey() {
        rejects("prod", "TELEGRAM_FINGERPRINT_KEY", "required", null);
    }

    @Test
    void prodRejectsBlankTelegramKey() {
        rejects("prod", "TELEGRAM_FINGERPRINT_KEY", "required", "");
    }

    @Test
    void prodRejectsNonRandomTelegramKeyFixture() {
        rejects("prod", "TELEGRAM_FINGERPRINT_KEY", "32 random bytes", "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA");
    }

    @Test
    void prodRejectsInsecureSessionCookieConfiguration() {
        rejects("prod", "server.servlet.session.cookie.secure", "must be true", null,
                "--server.servlet.session.cookie.secure=false");
    }

    @Test
    void prodRejectsHttpOrigin() {
        rejects("prod", "BROWSER_ORIGINS", "must contain exact HTTPS origins", null,
                "--app.security.browser-origins=http://localhost:5173");
    }

    @Test
    void prodRejectsWildcardOrigin() {
        rejects("prod", "BROWSER_ORIGINS", "must contain exact HTTPS origins", null,
                "--app.security.browser-origins=*");
    }

    private void rejects(String profiles, String setting, String reason, String key, String... extra) {
        List<String> args = new ArrayList<>(List.of("--spring.profiles.active=" + profiles,
                "--server.port=0", "--server.address=127.0.0.1",
                "--app.security.browser-origins=https://portfolio.example.invalid", "--spring.datasource.url=" + DB.getJdbcUrl(),
                "--spring.datasource.username=" + DB.getUsername(), "--spring.datasource.password=" + DB.getPassword(),
                "--app.market-data.base-url=", "--notifications.webhook-url="));
        if (key != null) args.add("--app.security.telegram-fingerprint-key=" + key);
        args.addAll(List.of(extra));
        assertThatThrownBy(() -> {
            try (ConfigurableApplicationContext ignored = SpringApplication.run(PortfolioTrackerApplication.class,
                    args.toArray(String[]::new))) {
                // A booted web context is a contract violation for this input.
            }
        }).hasStackTraceContaining(setting + ": " + reason);
    }
}
