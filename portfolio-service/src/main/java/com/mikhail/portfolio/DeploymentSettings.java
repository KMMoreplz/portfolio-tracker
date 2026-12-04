package com.mikhail.portfolio;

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
        if (profiles.length != 1 || !Set.of("dev", "test", "prod", "ledger-demo").contains(profiles[0])) {
            throw invalid("spring.profiles.active", "select exactly one of dev, test, prod, ledger-demo");
        }
        String profile = profiles[0];
        if (profile.equals("prod")) {
            String key = required(env, "app.security.jwt.secret", "JWT_SECRET");
            if (!random32(key)) throw invalid("JWT_SECRET", "32 random bytes encoded as unpadded base64url are required");
            serviceKey(env, "TELEGRAM_WORKLOAD_KEY", "e1.telegram.workload-key", "pt-workload-", false);
            serviceKey(env, "PORTFOLIO_EVENTS_KEY", "e1.telegram.portfolio-events-key", "pt-p-event-",
                    !value(env, "notifications.webhook-url").isBlank());
        }
        String url = required(env, "spring.datasource.url", "PORTFOLIO_DB_URL (spring.datasource.url)");
        if (!Boolean.TRUE.equals(env.getProperty("spring.flyway.enabled", Boolean.class))) {
            throw invalid("spring.flyway.enabled", "migrations are required");
        }
        if (profile.equals("ledger-demo")) {
            if (!url.equals("jdbc:postgresql://db:5432/portfolio_ledger_demo")) {
                throw invalid("spring.datasource.url", "ledger-demo requires its private Compose database");
            }
            for (String endpoint : Set.of("notifications.webhook-url", "app.market-data.base-url")) {
                if (!value(env, endpoint).isBlank()) throw invalid(endpoint, "must be empty in ledger-demo");
            }
        }
        if (profile.equals("test")) {
            if (!url.matches("jdbc:postgresql://(?:localhost|127\\.0\\.0\\.1|\\[::1\\]):\\d+/test(?:\\?loggerLevel=OFF)?")) {
                throw invalid("spring.datasource.url", "test requires an isolated PostgreSQL test database on loopback");
            }
            required(env, "spring.datasource.username", "spring.datasource.username");
            required(env, "spring.datasource.password", "spring.datasource.password");
            if (!value(env, "spring.flyway.url").isBlank() || !value(env, "spring.flyway.user").isBlank()
                    || !value(env, "spring.flyway.password").isBlank()) {
                throw invalid("spring.flyway", "test Flyway must use the isolated test datasource");
            }
        } else {
            String expectedDatabase = profile.equals("ledger-demo") ? "ledger_demo" : profile;
            if (!url.matches("jdbc:postgresql://(?:[A-Za-z0-9_.-]+|\\[[0-9A-Fa-f:]+\\])(?::[0-9]+)?/portfolio_" + expectedDatabase)) {
                throw invalid("PORTFOLIO_DB_URL (spring.datasource.url)", "must name the database for the active profile");
            }
            if (!url.equals(value(env, "spring.flyway.url"))) {
                throw invalid("spring.flyway.url", "must equal the runtime database URL");
            }
            if (!value(env, "spring.datasource.username").equals("portfolio_runtime")) {
                throw invalid("spring.datasource.username", "must use the dedicated runtime role");
            }
            if (!value(env, "spring.flyway.user").equals("portfolio_migrator")) {
                throw invalid("spring.flyway.user", "must use the dedicated migration role");
            }
            String runtime = required(env, "spring.datasource.password", "PORTFOLIO_RUNTIME_PASSWORD");
            String migration = required(env, "spring.flyway.password", "PORTFOLIO_MIGRATOR_PASSWORD");
            if (runtime.equals(migration)) throw invalid("PORTFOLIO_MIGRATOR_PASSWORD", "must differ from runtime password");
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
