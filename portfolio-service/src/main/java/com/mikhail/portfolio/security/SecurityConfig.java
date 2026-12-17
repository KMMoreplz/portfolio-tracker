package com.mikhail.portfolio.security;

import com.mikhail.portfolio.tracking.TrackedInstrumentSnapshotController;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.Cookie;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.logout.CookieClearingLogoutHandler;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.util.Arrays;
import java.util.List;

@Configuration
@EnableWebSecurity
public class SecurityConfig {

    private static final String SESSION_USER_HEADER = "X-Session-User";
    private final RestAuthenticationEntryPoint authenticationEntryPoint;
    private final RestAccessDeniedHandler accessDeniedHandler;

    public SecurityConfig(RestAuthenticationEntryPoint authenticationEntryPoint,
                          RestAccessDeniedHandler accessDeniedHandler) {
        this.authenticationEntryPoint = authenticationEntryPoint;
        this.accessDeniedHandler = accessDeniedHandler;
    }

    // Workloads keep their own credentials; neither browser sessions nor browser CORS apply.
    @Bean
    @Order(1)
    SecurityFilterChain workloadSecurity(HttpSecurity http, Environment env) throws Exception {
        return http.securityMatcher("/api/telegram/**", "/internal/**")
                .csrf(csrf -> csrf.disable())
                .requestCache(cache -> cache.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> {
                    if (!demo(env)) {
                        auth.requestMatchers(HttpMethod.GET, TrackedInstrumentSnapshotController.PATH).permitAll()
                                .requestMatchers(HttpMethod.POST, "/api/telegram/link", "/api/telegram/result",
                                        "/api/telegram/resume", "/api/telegram/unlink", "/api/telegram/cancel").permitAll()
                                .requestMatchers(HttpMethod.GET, "/api/telegram/portfolios", "/api/telegram/settings",
                                        "/api/telegram/portfolios/*/metrics", "/api/telegram/portfolios/*/dividend-calendar",
                                        "/api/telegram/ledger-accounts", "/api/telegram/ledger-accounts/*/summary",
                                        "/api/telegram/ledger-accounts/*/calendar",
                                        "/api/telegram/ledger-accounts/*/broker-portfolio").permitAll();
                    }
                    auth.anyRequest().denyAll();
                })
                .exceptionHandling(ex -> ex.authenticationEntryPoint(authenticationEntryPoint).accessDeniedHandler(accessDeniedHandler))
                .build();
    }

    @Bean
    SecurityFilterChain browserSecurity(HttpSecurity http, Environment env) throws Exception {
        var configuration = new CorsConfiguration();
        configuration.setAllowedOrigins(Arrays.stream(env.getRequiredProperty("app.security.browser-origins").split(","))
                .map(String::strip).toList());
        configuration.setAllowedMethods(List.of("GET", "POST", "PUT", "DELETE"));
        configuration.setAllowedHeaders(List.of("Content-Type", "X-CSRF-TOKEN"));
        configuration.setExposedHeaders(List.of(SESSION_USER_HEADER));
        configuration.setAllowCredentials(true);
        var corsSource = new UrlBasedCorsConfigurationSource();
        corsSource.registerCorsConfiguration("/api/**", configuration);
        var expiredCookie = new Cookie(env.getRequiredProperty("server.servlet.session.cookie.name"), "");
        expiredCookie.setPath("/");
        expiredCookie.setHttpOnly(true);
        expiredCookie.setSecure(env.getRequiredProperty("server.servlet.session.cookie.secure", Boolean.class));
        expiredCookie.setAttribute("SameSite", "Lax");
        expiredCookie.setMaxAge(0);

        return http
                .cors(cors -> cors.configurationSource(corsSource))
                .requestCache(cache -> cache.disable())
                // Do not share the old HttpSession's CSRF state across a credential change.
                .sessionManagement(session -> session.sessionFixation(fixation -> fixation.newSession()))
                .headers(headers -> headers.addHeaderWriter((request, response) -> {
                    var auth = SecurityContextHolder.getContext().getAuthentication();
                    if (request.getRequestURI().startsWith(request.getContextPath() + "/api/")
                            && auth != null && auth.isAuthenticated() && auth.getPrincipal() instanceof SessionUser user) {
                        // Response metadata only; never use a browser-supplied identity for authorization.
                        response.setHeader(SESSION_USER_HEADER, Long.toString(user.userId()));
                    }
                }))
                .authorizeHttpRequests(auth -> {
                    auth.dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                            .requestMatchers(HttpMethod.GET, "/api/auth/csrf").permitAll()
                            .requestMatchers(HttpMethod.POST, "/api/auth/login", "/api/auth/logout").permitAll();
                    if (demo(env)) {
                        auth.requestMatchers(HttpMethod.GET, "/api/ledger-demo", "/api/ledger-demo/accounts/*/cash",
                                        "/api/ledger-accounts/*/positions/*", "/api/ledger-accounts/*/cash",
                                        "/api/ledger-accounts/*/operations/*/revisions").hasRole("USER")
                                .requestMatchers(HttpMethod.POST, "/api/ledger-accounts/*/operations/*/revisions").hasRole("USER")
                                .anyRequest().denyAll();
                        return;
                    }
                    auth.requestMatchers(HttpMethod.POST, "/api/auth/register").permitAll()
                            .requestMatchers("/", "/app.js", "/styles.css", "/favicon.ico", "/error").permitAll()
                            .anyRequest().hasRole("USER");
                })
                .formLogin(form -> form.loginPage("/api/auth/login").loginProcessingUrl("/api/auth/login")
                        .usernameParameter("email")
                        .successHandler((request, response, authentication) -> response.setStatus(204))
                        .failureHandler(authenticationEntryPoint::loginFailed))
                .logout(logout -> logout.logoutUrl("/api/auth/logout")
                        .addLogoutHandler(new CookieClearingLogoutHandler(expiredCookie))
                        .logoutSuccessHandler((request, response, authentication) -> response.setStatus(204)))
                .exceptionHandling(ex -> ex.authenticationEntryPoint(authenticationEntryPoint).accessDeniedHandler(accessDeniedHandler))
                .build();
    }

    private static boolean demo(Environment env) {
        return env.matchesProfiles("ledger-demo") || (env.matchesProfiles("test")
                && env.getProperty("app.ledger-demo.enabled", Boolean.class, false));
    }

    @Bean
    PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }
}
