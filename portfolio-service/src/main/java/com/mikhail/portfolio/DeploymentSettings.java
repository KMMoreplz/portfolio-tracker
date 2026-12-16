package com.mikhail.portfolio;

import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

import java.net.URI;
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
        browserSettings(env, profile);
        if (profile.equals("prod")) {
            // Validate 256-bit base64url secret here while TelegramLinkService reads UTF-8 bytes for dev/DB compatibility.
            String key = required(env, "app.security.telegram-fingerprint-key", "TELEGRAM_FINGERPRINT_KEY");
            if (!random32(key)) throw invalid("TELEGRAM_FINGERPRINT_KEY", "32 random bytes encoded as unpadded base64url are required");
            serviceKey(env, "TELEGRAM_WORKLOAD_KEY", "e1.telegram.workload-key", "pt-workload-", false);
            serviceKey(env, "PORTFOLIO_EVENTS_KEY", "e1.telegram.portfolio-events-key", "pt-p-event-",
                    !value(env, "notifications.webhook-url").isBlank());
            String workloadKey = env.getProperty("e1.telegram.workload-key", value(env, "TELEGRAM_WORKLOAD_KEY"));
            String eventsKey = env.getProperty("e1.telegram.portfolio-events-key", value(env, "PORTFOLIO_EVENTS_KEY"));
            String trackedKey = env.getProperty("app.market-tracked.read-key", value(env, "MARKET_TRACKED_READ_KEY"));
            if (!workloadKey.isBlank() && (workloadKey.equals(eventsKey) || workloadKey.equals(trackedKey))) {
                throw invalid("TELEGRAM_WORKLOAD_KEY", "must differ from event and market-tracked keys");
            }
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

    private static void browserSettings(Environment env, String profile) {
        String origins = value(env, "app.security.browser-origins");
        boolean production = profile.equals("prod");
        String cookiePrefix = switch (profile) {
            case "dev" -> "PORTFOLIO_DEV_";
            case "ledger-demo" -> "PORTFOLIO_LEDGER_DEMO_";
            default -> null;
        };
        if (cookiePrefix != null && !value(env, "server.servlet.session.cookie.name")
                .matches(cookiePrefix + "[A-Za-z0-9_-]+")) {
            throw invalid("server.servlet.session.cookie.name", "must start with " + cookiePrefix
                    + " and end with a non-empty instance name (letters, digits, hyphens or underscores)");
        }
        if (production && !Boolean.TRUE.equals(env.getProperty("server.servlet.session.cookie.secure", Boolean.class))) {
            throw invalid("server.servlet.session.cookie.secure", "must be true in prod");
        }
        if (origins.isBlank()) throw invalid("BROWSER_ORIGINS", "at least one exact browser origin is required");
        for (String item : origins.split(",", -1)) {
            URI origin;
            try {
                origin = URI.create(item.strip());
            } catch (IllegalArgumentException ex) {
                throw invalid("BROWSER_ORIGINS", "must contain only exact browser origins");
            }
            String host = origin.getHost();
            boolean loopback = host != null && Set.of("localhost", "127.0.0.1", "[::1]").contains(host);
            boolean scheme = "https".equals(origin.getScheme()) ||
                    (!production && loopback && "http".equals(origin.getScheme()));
            if (!scheme || host == null || origin.getUserInfo() != null || !"".equals(origin.getRawPath())
                    || origin.getRawQuery() != null || origin.getRawFragment() != null
                    || origin.getPort() == 0 || origin.getPort() > 65535
                    || !origin.getRawAuthority().equals(host + (origin.getPort() == -1 ? "" : ":" + origin.getPort()))) {
                throw invalid("BROWSER_ORIGINS", "must contain exact HTTPS origins (local HTTP only outside prod)");
            }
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
