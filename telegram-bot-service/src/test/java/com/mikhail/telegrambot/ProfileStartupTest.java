package com.mikhail.telegrambot;

import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProfileStartupTest {
    @Test
    void explicitDevelopmentAndTestTogetherAreRejected() {
        assertThatThrownBy(() -> {
            try (ConfigurableApplicationContext ignored = SpringApplication.run(TelegramBotApplication.class,
                    "--spring.profiles.active=dev,test", "--server.port=0",
                    "--spring.datasource.url=jdbc:h2:mem:e14_red;DB_CLOSE_DELAY=-1",
                    "--telegram.bot-token=", "--portfolio-service.base-url=")) {
                // No network or filesystem database is needed to demonstrate the unsafe combination.
            }
        }).hasStackTraceContaining("spring.profiles.active: select exactly one");
    }
}
