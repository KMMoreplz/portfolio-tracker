package com.mikhail.telegrambot;

import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

import java.util.Base64;
import java.util.HashSet;
import java.util.Set;

/** Validates effective inputs before any datasource, migration or HTTP client is initialized. */
@Configuration(proxyBeanMethods = false)
class DeploymentSettings {
    @Bean
    static BeanFactoryPostProcessor deploymentSettingsGuard(Environment env) {
        return ignored -> validate(env);
    }

    private static void validate(Environment env) {
        String[] profiles = env.getActiveProfiles();
        if (profiles.length != 1 || !Set.of("dev", "test", "prod").contains(profiles[0])) {
            throw invalid("spring.profiles.active", "select exactly one of dev, test, prod");
        }
        String profile = profiles[0];
        String url = required(env, "spring.datasource.url", "BOT_DB_URL (spring.datasource.url)");
        if (profile.equals("test")) {
            if (!url.matches("jdbc:h2:mem:[A-Za-z0-9_-]+(?:;DB_CLOSE_DELAY=-1)?")
                    || !value(env, "telegram.bot-token").isBlank()) {
                throw invalid("test datasource/telegram.bot-token", "test requires memory-only H2 and no Telegram token");
            }
        } else if (profile.equals("prod")) {
            if (!url.matches("jdbc:h2:file:/(?:[A-Za-z0-9_-]+/)*prod-bot(?:;DB_CLOSE_ON_EXIT=FALSE)?")) {
                throw invalid("BOT_DB_URL", "prod requires an absolute H2 file path named prod-bot");
            }
            serviceKey(env, "TELEGRAM_WORKLOAD_KEY", "e1.telegram.workload-key", "pt-workload-",
                    !value(env, "portfolio-service.base-url").isBlank());
            serviceKey(env, "PORTFOLIO_EVENTS_KEY", "e1.telegram.portfolio-events-key", "pt-p-event-", false);
            serviceKey(env, "MARKET_EVENTS_KEY", "e1.telegram.market-events-key", "pt-m-event-", false);
        } else if (!url.matches("jdbc:h2:file:\\.?(?:/[A-Za-z0-9_-]+)*/dev-bot(?:;DB_CLOSE_ON_EXIT=FALSE)?")) {
            throw invalid("BOT_DB_URL", "dev requires a separate H2 file named dev-bot");
        }
    }

    private static String value(Environment env, String name) {
        return env.getProperty(name, "");
    }

    private static String required(Environment env, String name, String setting) {
        String value = value(env, name);
        if (value.isBlank()) throw invalid(setting, "required and must not be blank");
        return value;
    }

    private static IllegalStateException invalid(String setting, String reason) {
        return new IllegalStateException(setting + ": " + reason);
    }

    private static void serviceKey(Environment env, String name, String property, String rolePrefix, boolean enabled) {
        String key = env.getProperty(property, value(env, name));
        if (key.isBlank() && !enabled) return;
        if (key.isBlank()) throw invalid(name, "required when the integration is enabled");
        if (!key.startsWith(rolePrefix) || !random32(key.substring(rolePrefix.length()))) {
            throw invalid(name, "must use its role prefix and 32 random bytes encoded as unpadded base64url");
        }
    }

    private static boolean random32(String key) {
        if (!key.matches("[A-Za-z0-9_-]{43}")) return false;
        byte[] bytes = Base64.getUrlDecoder().decode(key);
        if (bytes.length != 32 || !Base64.getUrlEncoder().withoutPadding().encodeToString(bytes).equals(key)) return false;
        Set<Byte> distinct = new HashSet<>();
        boolean increasing = true;
        boolean decreasing = true;
        for (int i = 0; i < bytes.length; i++) {
            distinct.add(bytes[i]);
            if (i == 0) continue;
            int step = bytes[i] - bytes[i - 1];
            increasing &= step == 1;
            decreasing &= step == -1;
        }
        return distinct.size() >= 16 && !increasing && !decreasing;
    }
}
