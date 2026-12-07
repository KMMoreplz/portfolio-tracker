package com.mikhail.portfolio;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.UUID;

import static org.hamcrest.Matchers.blankOrNullString;
import static org.hamcrest.Matchers.not;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Регистрация, вход и защита API: без сессии защищённый эндпоинт отвечает 401 в формате ApiError.
 */
@ActiveProfiles("test")
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class AuthApiIntegrationTest {

    @Container
    static PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void registrationCreatesAccountButRequiresLogin() throws Exception {
        String email = randomEmail();
        var csrf = fetchCsrf(null);
        mockMvc.perform(post("/api/auth/register").session(csrf.session()).header(csrf.name(), csrf.value())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"%s\",\"password\":\"strong-password-1\"}".formatted(email)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.accessToken").doesNotExist())
                .andExpect(jsonPath("$.email").value(email))
                .andExpect(jsonPath("$.id").isNumber());
        mockMvc.perform(get("/api/auth/me").session(csrf.session())).andExpect(status().isUnauthorized());
    }

    @Test
    void register_duplicateEmail_returns409() throws Exception {
        String email = randomEmail();
        String body = """
                {"email": "%s", "password": "strong-password-1"}
                """.formatted(email);

        mockMvc.perform(post("/api/auth/register").with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated());

        mockMvc.perform(post("/api/auth/register").with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("уже зарегистрирован")));
    }

    @Test
    void register_shortPassword_returns400WithFieldError() throws Exception {
        mockMvc.perform(post("/api/auth/register").with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email": "%s", "password": "short"}
                                """.formatted(randomEmail())))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("password"));
    }

    @Test
    void formLoginRotatesSessionAndCsrfLogoutEndsServerSession() throws Exception {
        String email = randomEmail();
        var registration = TestBrowserSession.register(mockMvc, email);
        int userId = body(registration).path("id").intValue();
        var csrf = fetchCsrf(null);
        String anonymousId = csrf.session().getId();
        var login = mockMvc.perform(post("/api/auth/login").session(csrf.session()).header(csrf.name(), csrf.value())
                        .with(request -> {
                            request.setRequestedSessionId(anonymousId);
                            request.setRequestedSessionIdValid(true);
                            return request;
                        })
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("email", "  " + email.toUpperCase(java.util.Locale.ROOT) + "  ")
                        .param("password", TestBrowserSession.PASSWORD))
                .andExpect(status().isNoContent()).andReturn();
        var browser = (MockHttpSession) login.getRequest().getSession(false);
        assertThat(browser.getId()).isNotEqualTo(anonymousId);
        assertThat(browser).isNotSameAs(csrf.session());
        mockMvc.perform(get("/api/auth/me").session(browser)).andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(userId)).andExpect(jsonPath("$.email").value(email));
        mockMvc.perform(post("/api/portfolios").session(browser).header(csrf.name(), csrf.value())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"Before rotation\"}"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.error").value("CSRF"));
        mockMvc.perform(post("/api/auth/logout").session(browser)).andExpect(status().isForbidden());
        var authenticatedCsrf = fetchCsrf(browser);
        mockMvc.perform(post("/api/portfolios").session(browser).header(authenticatedCsrf.name(), authenticatedCsrf.value())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"Browser owner portfolio\"}"))
                .andExpect(status().isCreated());
        mockMvc.perform(get("/api/portfolios").session(browser)).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].name").value("Browser owner portfolio"));
        mockMvc.perform(post("/api/auth/logout").session(browser).header(authenticatedCsrf.name(), authenticatedCsrf.value()))
                .andExpect(status().isNoContent());
        assertThat(browser.isInvalid()).isTrue();
        mockMvc.perform(get("/api/auth/me")).andExpect(status().isUnauthorized());
    }

    @Test
    void browserResponsesIdentifyTheAuthenticatedAccountAcrossNormalSignIns() throws Exception {
        var firstEmail = randomEmail();
        var secondEmail = randomEmail();
        String firstId = body(TestBrowserSession.register(mockMvc, firstEmail)).path("id").asText();
        String secondId = body(TestBrowserSession.register(mockMvc, secondEmail)).path("id").asText();
        var first = signIn(firstEmail, fetchCsrf(null), firstId);
        mockMvc.perform(get("/api/auth/csrf").session(first))
                .andExpect(header().string("X-Session-User", firstId));
        mockMvc.perform(get("/api/portfolios").session(first))
                .andExpect(status().isOk()).andExpect(header().string("X-Session-User", firstId));

        var second = signIn(secondEmail, fetchCsrf(first), secondId);
        mockMvc.perform(get("/api/auth/csrf").session(second))
                .andExpect(header().string("X-Session-User", secondId));
        mockMvc.perform(get("/api/portfolios").session(second))
                .andExpect(status().isOk()).andExpect(header().string("X-Session-User", secondId));
    }

    private MockHttpSession signIn(String email, BrowserCsrf csrf, String userId) throws Exception {
        var result = mockMvc.perform(post("/api/auth/login").session(csrf.session())
                        .header(csrf.name(), csrf.value()).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("email", email).param("password", TestBrowserSession.PASSWORD))
                .andExpect(status().isNoContent()).andExpect(header().string("X-Session-User", userId)).andReturn();
        return (MockHttpSession) result.getRequest().getSession(false);
    }

    @Test
    void loginWrongPasswordReturnsJson401() throws Exception {
        var email = randomEmail();
        TestBrowserSession.register(mockMvc, email);
        var csrf = fetchCsrf(null);
        mockMvc.perform(post("/api/auth/login").session(csrf.session()).header(csrf.name(), csrf.value())
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("email", email).param("password", "wrong-password-1"))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.status").value(401))
                .andExpect(jsonPath("$.message").value("Неверный email или пароль"));
    }

    @Test
    void meRejectsStaleSessionEvenIfEmailWasRegisteredAgain() throws Exception {
        var email = randomEmail();
        var registration = TestBrowserSession.register(mockMvc, email);
        var old = TestBrowserSession.login(mockMvc, email);
        jdbc.sql("DELETE FROM users WHERE id = :id").param("id", body(registration).path("id").longValue()).update();
        var current = TestBrowserSession.registerAndLogin(mockMvc, email);
        mockMvc.perform(get("/api/auth/me").with(current)).andExpect(status().isOk());
        mockMvc.perform(get("/api/auth/me").with(old)).andExpect(status().isUnauthorized());
    }

    @Autowired
    private org.springframework.jdbc.core.simple.JdbcClient jdbc;

    private record BrowserCsrf(MockHttpSession session, String name, String value) {}

    private BrowserCsrf fetchCsrf(MockHttpSession existing) throws Exception {
        var request = get("/api/auth/csrf");
        if (existing != null) request.session(existing);
        var response = mockMvc.perform(request).andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store")).andReturn();
        var token = body(response);
        return new BrowserCsrf((MockHttpSession) response.getRequest().getSession(false),
                token.path("headerName").asText(), token.path("token").asText());
    }

    private JsonNode body(MvcResult result) {
        return objectMapper.readTree(result.getResponse().getContentAsByteArray());
    }

    @Test
    void protectedApi_withoutSession_returns401Json() throws Exception {
        mockMvc.perform(get("/api/portfolios"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.status").value(401))
                .andExpect(jsonPath("$.message").value(not(blankOrNullString())))
                .andExpect(jsonPath("$.path").value("/api/portfolios"));

        mockMvc.perform(post("/api/portfolios").with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name": "Без сессии"}
                                """))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void me_withoutSession_returns401() throws Exception {
        mockMvc.perform(get("/api/auth/me"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.status").value(401));
    }

    @Test
    void legacyBearerWithoutSession_returns401() throws Exception {
        mockMvc.perform(get("/api/portfolios")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer not-a-valid.jwt.token"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.status").value(401));
    }

    @Test
    void pagesAndAssets_areOpenWithoutSession() throws Exception {
        mockMvc.perform(get("/")).andExpect(status().isOk());
        mockMvc.perform(get("/app.js")).andExpect(status().isOk());
        mockMvc.perform(get("/styles.css")).andExpect(status().isOk());
    }

    @Test
    void anonymousBrowserCanReadCsrfToken() throws Exception {
        mockMvc.perform(get("/api/auth/csrf"))
                .andExpect(status().isOk())
                .andExpect(header().doesNotExist("X-Session-User"))
                .andExpect(jsonPath("$.headerName").value("X-CSRF-TOKEN"))
                .andExpect(jsonPath("$.token").value(not(blankOrNullString())));
    }

    @Test
    void registrationWithoutCsrfReturns403() throws Exception {
        mockMvc.perform(post("/api/auth/register").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"%s\",\"password\":\"strong-password-1\"}".formatted(randomEmail())))
                .andExpect(status().isForbidden());
    }

    @Test
    void loginWithoutCsrfReturns403() throws Exception {
        mockMvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("email", randomEmail()).param("password", "strong-password-1"))
                .andExpect(status().isForbidden());
    }

    @Test
    void configuredOriginCanPreflightCredentialedBrowserApi() throws Exception {
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options("/api/auth/login")
                        .header(HttpHeaders.ORIGIN, "http://localhost:5173")
                        .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "POST")
                        .header(HttpHeaders.ACCESS_CONTROL_REQUEST_HEADERS, "content-type,x-csrf-token"))
                .andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header()
                        .string(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN, "http://localhost:5173"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header()
                        .string(HttpHeaders.ACCESS_CONTROL_ALLOW_CREDENTIALS, "true"));
    }

    @Test
    void unlistedOriginDoesNotReceiveCorsAccess() throws Exception {
        mockMvc.perform(options("/api/auth/login")
                        .header(HttpHeaders.ORIGIN, "http://localhost:5174")
                        .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "POST"))
                .andExpect(status().isForbidden())
                .andExpect(header().doesNotExist(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN));
    }

    @Test
    void browserCorsIsNotEnabledForWorkloads() throws Exception {
        for (String path : new String[]{"/api/telegram/settings", "/internal/market/tracked-instruments"}) {
            mockMvc.perform(options(path).header(HttpHeaders.ORIGIN, "http://localhost:5173")
                            .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "GET"))
                    .andExpect(status().isUnauthorized())
                    .andExpect(header().doesNotExist(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN));
        }
    }

    private String randomEmail() {
        return "auth-" + UUID.randomUUID() + "@example.com";
    }
}
