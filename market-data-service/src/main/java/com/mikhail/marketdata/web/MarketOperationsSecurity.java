package com.mikhail.marketdata.web;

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
import java.util.Arrays;

@Configuration
class MarketOperationsSecurity implements WebMvcConfigurer {
    private final byte[] key;
    private final byte[] eventsKey;

    MarketOperationsSecurity(
            @Value("${e1.market.operations-key:${MARKET_OPERATIONS_KEY:}}") String key,
            @Value("${e1.telegram.market-events-key:${MARKET_EVENTS_KEY:}}") String eventsKey) {
        this.key = key.isBlank() ? new byte[0] : key.getBytes(StandardCharsets.UTF_8);
        this.eventsKey = eventsKey.isBlank() ? new byte[0] : eventsKey.getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(guard(false)).addPathPatterns("/api/tickers", "/api/tickers/**", "/api/refresh");
        registry.addInterceptor(guard(true)).addPathPatterns("/api/quotes", "/api/news");
    }

    private HandlerInterceptor guard(boolean allowExplicitTickers) {
        return new HandlerInterceptor() {
            @Override
            public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
                // Use the same splitting/trim rule as the market controllers; blank input selects the internal universe.
                String[] tickers = request.getParameterValues("tickers");
                if (allowExplicitTickers && tickers != null && tickers.length == 1
                        && Arrays.stream(tickers[0].split(",")).anyMatch(value -> !value.trim().isEmpty())) return true;
                var headers = request.getHeaders("X-Service-Key");
                String provided = headers.hasMoreElements() ? headers.nextElement() : "";
                boolean distinctRoleKey = eventsKey.length == 0 || !MessageDigest.isEqual(key, eventsKey);
                if (key.length > 0 && distinctRoleKey
                        && request.getHeader(HttpHeaders.AUTHORIZATION) == null
                        && !headers.hasMoreElements()
                        && MessageDigest.isEqual(key, provided.getBytes(StandardCharsets.UTF_8))) return true;
                response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
                response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                return false;
            }
        };
    }
}
