package com.mikhail.portfolio.broker;


import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ActiveProfiles("test")
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class BrokerBrowserBoundaryTest {
    @Container static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:17-alpine");
    @DynamicPropertySource static void properties(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", PG::getJdbcUrl);
        r.add("spring.datasource.username", PG::getUsername);
        r.add("spring.datasource.password", PG::getPassword);
    }
    @Autowired MockMvc mvc;

    @Test void featureStatusIsSafeWithoutDeploymentYetExistingSessionAndCsrfStillApply() throws Exception {
        mvc.perform(get("/api/broker-connections/status")).andExpect(status().isUnauthorized());
        var register = mvc.perform(post("/api/auth/register").with(csrf().asHeader()).contentType("application/json")
                .content("{\"email\":\"broker-boundary@fixture.invalid\",\"password\":\"synthetic-long-password\"}"));
        register.andExpect(status().isCreated());
        var result = mvc.perform(post("/api/auth/login").with(csrf().asHeader()).param("email", "broker-boundary@fixture.invalid")
                .param("password", "synthetic-long-password")).andExpect(status().isNoContent()).andReturn();
        var session = (MockHttpSession) result.getRequest().getSession(false);
        mvc.perform(get("/api/broker-connections/status").session(session)).andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.enabled").value(false));
        mvc.perform(post("/api/broker-connections/drafts").session(session).contentType("application/json")
                .content("{\"environment\":\"SANDBOX\"}")).andExpect(status().isForbidden());
        mvc.perform(post("/api/broker-connections/drafts").session(session).with(csrf().asHeader()).contentType("application/json")
                .content("{\"environment\":\"SANDBOX\"}")).andExpect(status().isServiceUnavailable());
    }
}
