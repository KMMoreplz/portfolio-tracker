package com.mikhail.portfolio.web;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

@Configuration
class TelegramWorkloadSecurity implements WebMvcConfigurer {
    private final String key;

    TelegramWorkloadSecurity(@Value("${e1.telegram.workload-key:${TELEGRAM_WORKLOAD_KEY:}}") String key) {
        this.key = key;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new HandlerInterceptor() {
            @Override
            public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
                var values = request.getHeaders("X-Service-Key");
                String presented = values.hasMoreElements() ? values.nextElement() : "";
                if (!key.isBlank() && !values.hasMoreElements() && MessageDigest.isEqual(
                        key.getBytes(StandardCharsets.UTF_8), presented.getBytes(StandardCharsets.UTF_8))) {
                    return true;
                }
                response.setHeader("Cache-Control", "no-store");
                response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                return false;
            }
        }).addPathPatterns("/api/telegram/**");
    }
}
