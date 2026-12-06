package com.mikhail.portfolio;

import com.mikhail.portfolio.security.SessionUser;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

record TestBrowserSession(MockHttpSession session) implements RequestPostProcessor {
    static final String PASSWORD = "fixture-only-browser-passphrase";

    static MvcResult register(MockMvc mvc, String email) throws Exception {
        return mvc.perform(post("/api/auth/register").with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"%s\",\"password\":\"%s\"}".formatted(email, PASSWORD)))
                .andExpect(status().isCreated()).andReturn();
    }

    static TestBrowserSession login(MockMvc mvc, String email) throws Exception {
        var result = mvc.perform(post("/api/auth/login").with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("email", email).param("password", PASSWORD))
                .andExpect(status().isNoContent()).andReturn();
        return new TestBrowserSession((MockHttpSession) result.getRequest().getSession(false));
    }

    static TestBrowserSession registerAndLogin(MockMvc mvc, String email) throws Exception {
        register(mvc, email);
        return login(mvc, email);
    }

    /** Test fixture for users already seeded by SQL; no password/login required. */
    static TestBrowserSession seeded(long id, String email) {
        var principal = new SessionUser(id, email, "fixture-hash-not-used");
        principal.eraseCredentials();
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(principal, null, principal.getAuthorities()));
        var session = new MockHttpSession();
        session.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY, context);
        return new TestBrowserSession(session);
    }

    @Override
    public org.springframework.mock.web.MockHttpServletRequest postProcessRequest(
            org.springframework.mock.web.MockHttpServletRequest request) {
        request.setSession(session);
        if (!java.util.Set.of("GET", "HEAD", "OPTIONS", "TRACE").contains(request.getMethod())) {
            return csrf().asHeader().postProcessRequest(request);
        }
        return request;
    }
}
