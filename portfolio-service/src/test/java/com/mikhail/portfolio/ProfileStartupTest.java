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
    void prodDoesNotFallBackToBuiltInJwtSecret() {
        rejects("prod", "JWT_SECRET", "required", null);
    }

    @Test
    void prodRejectsBlankJwt() {
        rejects("prod", "JWT_SECRET", "required", "");
    }

    @Test
    void prodRejectsNonRandomJwtFixture() {
        rejects("prod", "JWT_SECRET", "32 random bytes", "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA");
    }

    private void rejects(String profiles, String setting, String reason, String key) {
        List<String> args = new ArrayList<>(List.of("--spring.profiles.active=" + profiles,
                "--server.port=0", "--spring.datasource.url=" + DB.getJdbcUrl(),
                "--spring.datasource.username=" + DB.getUsername(), "--spring.datasource.password=" + DB.getPassword(),
                "--app.market-data.base-url=", "--notifications.webhook-url="));
        if (key != null) args.add("--app.security.jwt.secret=" + key);
        assertThatThrownBy(() -> {
            try (ConfigurableApplicationContext ignored = SpringApplication.run(PortfolioTrackerApplication.class,
                    args.toArray(String[]::new))) {
                // A booted web context is a contract violation for this input.
            }
        }).hasStackTraceContaining(setting + ": " + reason);
    }
}
