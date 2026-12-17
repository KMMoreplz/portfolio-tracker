package com.mikhail.telegrambot.web;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

@Configuration
class EventWebhookSecurity implements WebMvcConfigurer {

    private static final String SERVICE_KEY_HEADER = "X-Service-Key";

    private final String portfolioKey;
    private final String marketKey;
    private final String workloadKey;

    EventWebhookSecurity(
            @Value("${e1.telegram.portfolio-events-key:${PORTFOLIO_EVENTS_KEY:}}") String portfolioKey,
            @Value("${e1.telegram.market-events-key:${MARKET_EVENTS_KEY:}}") String marketKey,
            @Value("${e1.telegram.workload-key:${TELEGRAM_WORKLOAD_KEY:}}") String workloadKey) {
        this.portfolioKey = portfolioKey;
        this.marketKey = marketKey;
        this.workloadKey = workloadKey;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(requireKey(portfolioKey))
                .addPathPatterns("/api/events", "/api/events/payout", "/api/events/bot-info");
        registry.addInterceptor(requireKey(marketKey)).addPathPatterns("/api/events/price");
    }

    private HandlerInterceptor requireKey(String expectedKey) {
        return new HandlerInterceptor() {
            @Override
            public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
                var headers = request.getHeaders(SERVICE_KEY_HEADER);
                String presentedKey = headers.hasMoreElements() ? headers.nextElement() : "";
                boolean distinctRoleKeys = !portfolioKey.equals(marketKey)
                        && (workloadKey.isBlank() || !expectedKey.equals(workloadKey));
                if (!expectedKey.isBlank() && distinctRoleKeys
                        && request.getHeader(HttpHeaders.AUTHORIZATION) == null
                        && !headers.hasMoreElements()
                        && MessageDigest.isEqual(expectedKey.getBytes(StandardCharsets.UTF_8),
                        presentedKey.getBytes(StandardCharsets.UTF_8))) {
                    return true;
                }
                response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
                response.setStatus(HttpStatus.UNAUTHORIZED.value());
                return false;
            }
        };
    }
}
