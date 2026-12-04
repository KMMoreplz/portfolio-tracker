package com.mikhail.portfolio.security;

import com.mikhail.portfolio.tracking.TrackedInstrumentSnapshotController;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.config.Customizer;
import org.springframework.security.web.SecurityFilterChain;

/**
 * Без Stateless-сессий: клиенты шлют заголовок Authorization: Bearer &lt;JWT&gt;.
 * Без аутентификации доступны только регистрация/вход и страница дашборда со статикой;
 * весь остальной API отвечает 401 в формате ApiError.
 */
@Configuration
@EnableWebSecurity
public class SecurityConfig {

    private final RestAuthenticationEntryPoint authenticationEntryPoint;
    private final RestAccessDeniedHandler accessDeniedHandler;

    public SecurityConfig(RestAuthenticationEntryPoint authenticationEntryPoint,
                          RestAccessDeniedHandler accessDeniedHandler) {
        this.authenticationEntryPoint = authenticationEntryPoint;
        this.accessDeniedHandler = accessDeniedHandler;
    }

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http, org.springframework.core.env.Environment env) throws Exception {
        boolean demo = env.matchesProfiles("ledger-demo") || (env.matchesProfiles("test")
                && env.getProperty("app.ledger-demo.enabled", Boolean.class, false));
        http
                .csrf(csrf -> csrf.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> {
                    if (demo) {
                        auth.dispatcherTypeMatchers(jakarta.servlet.DispatcherType.ERROR).permitAll()
                                .requestMatchers(HttpMethod.POST, "/api/auth/login").permitAll()
                                .requestMatchers(HttpMethod.GET, "/api/ledger-demo", "/api/ledger-demo/accounts/*/cash",
                                        "/api/ledger-accounts/*/positions/*", "/api/ledger-accounts/*/cash",
                                        "/api/ledger-accounts/*/operations/*/revisions").authenticated()
                                .requestMatchers(HttpMethod.POST, "/api/ledger-accounts/*/operations/*/revisions").authenticated()
                                .anyRequest().denyAll();
                        return;
                    }
                    auth.requestMatchers(HttpMethod.POST, "/api/auth/register", "/api/auth/login").permitAll()
                        // The internal controller requires a dedicated tracked:read workload key before reading.
                        .requestMatchers(HttpMethod.GET, TrackedInstrumentSnapshotController.PATH).permitAll()
                        // The Telegram workload interceptor requires its own key on these exact routes.
                        .requestMatchers(HttpMethod.POST, "/api/telegram/link", "/api/telegram/result",
                                "/api/telegram/resume", "/api/telegram/unlink", "/api/telegram/cancel").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/telegram/portfolios", "/api/telegram/settings",
                                "/api/telegram/portfolios/*/metrics", "/api/telegram/portfolios/*/dividend-calendar").permitAll()
                        .requestMatchers("/", "/app.js", "/styles.css", "/favicon.ico", "/error").permitAll()
                        .anyRequest().authenticated();
                })
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint(authenticationEntryPoint)
                        .accessDeniedHandler(accessDeniedHandler))
                .oauth2ResourceServer(rs -> rs
                        // битый или просроченный токен тоже должен дать ответ в формате ApiError
                        .authenticationEntryPoint(authenticationEntryPoint)
                        .jwt(Customizer.withDefaults()));
        return http.build();
    }

    /** Декодер входящих токенов: тот же секрет HS256, что и у {@link JwtService}. */
    @Bean
    JwtDecoder jwtDecoder(JwtService jwtService) {
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withSecretKey(jwtService.signingKey())
                .macAlgorithm(MacAlgorithm.HS256)
                .build();
        decoder.setJwtValidator(JwtValidators.createDefaultWithValidators(
                new JwtClaimValidator<java.util.List<String>>("aud", aud -> aud != null && aud.contains("portfolio-web"))));
        return decoder;
    }

    @Bean
    PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    /** Менеджер аутентификации для проверки пароля при входе (UserDetailsService + BCrypt). */
    @Bean
    AuthenticationManager authenticationManager(
            org.springframework.security.config.annotation.authentication.configuration.AuthenticationConfiguration configuration)
            throws Exception {
        return configuration.getAuthenticationManager();
    }
}
