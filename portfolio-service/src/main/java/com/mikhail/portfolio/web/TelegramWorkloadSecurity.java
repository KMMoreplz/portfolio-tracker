package com.mikhail.portfolio.web;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

@Configuration
class TelegramWorkloadSecurity implements WebMvcConfigurer {
    private final String key;
    private final String eventsKey;
    private final String trackedReadKey;

    TelegramWorkloadSecurity(
            @Value("${e1.telegram.workload-key:${TELEGRAM_WORKLOAD_KEY:}}") String key,
            @Value("${e1.telegram.portfolio-events-key:${PORTFOLIO_EVENTS_KEY:}}") String eventsKey,
            @Value("${app.market-tracked.read-key:${MARKET_TRACKED_READ_KEY:}}") String trackedReadKey) {
        this.key = key;
        this.eventsKey = eventsKey;
        this.trackedReadKey = trackedReadKey;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new HandlerInterceptor() {
            @Override
            public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
                var values = request.getHeaders("X-Service-Key");
                String presented = values.hasMoreElements() ? values.nextElement() : "";
                boolean distinctRoleKey = (eventsKey.isBlank() || !key.equals(eventsKey))
                        && (trackedReadKey.isBlank() || !key.equals(trackedReadKey));
                if (!key.isBlank() && distinctRoleKey
                        && request.getHeader(HttpHeaders.AUTHORIZATION) == null
                        && !values.hasMoreElements()
                        && MessageDigest.isEqual(key.getBytes(StandardCharsets.UTF_8),
                        presented.getBytes(StandardCharsets.UTF_8))) {
                    return true;
                }
                response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
                response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                return false;
            }
        }).addPathPatterns("/api/telegram/**");
    }
}
