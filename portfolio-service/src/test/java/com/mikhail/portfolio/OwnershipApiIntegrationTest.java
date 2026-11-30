package com.mikhail.portfolio;

import com.mikhail.portfolio.notification.EventType;
import com.mikhail.portfolio.notification.PortfolioEventPublisher;
import com.mikhail.portfolio.security.JwtService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ActiveProfiles("test")
@SpringBootTest(properties = {"notifications.webhook-url=", "app.market-data.base-url="})
@AutoConfigureMockMvc
@Testcontainers
class OwnershipApiIntegrationTest {
    private static final String PATH = "/api/portfolios";
    private static final long MISSING_ID = Long.MAX_VALUE;
    private static final String CHANGE = """
            {"name": "changed", "baseCurrency": "USD"}
            """;

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:17-alpine");

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
    }

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcClient jdbc;
    @Autowired JwtService jwtService;
    @MockitoBean PortfolioEventPublisher publisher;

    private Account a;
    private Account b;

    @BeforeEach
    void registerIndependentUsers() throws Exception {
        a = register();
        b = register();
        assertThat(a.id()).isNotEqualTo(b.id());
        assertThat(jdbc.sql("SELECT count(*) FROM users WHERE id IN (:a, :b)")
                .param("a", a.id()).param("b", b.id()).query(Long.class).single()).isEqualTo(2);
    }

    @Test
    void createUsesStoredPrincipalRatherThanBodyOrHeader() throws Exception {
        long id = create(a, "mine", b.id());
        assertThat(row(id)).isEqualTo(new StoredPortfolio(a.id(), "mine", "RUB"));
        mvc.perform(get(PATH + "/{id}", id).header(HttpHeaders.AUTHORIZATION, a.bearer()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.id").value(id));
    }

    @Test
    void listsContainOnlyOwnersRowsAndAllowMultiplePortfolios() throws Exception {
        long first = create(a, "first", b.id());
        long second = create(a, "second", b.id());
        long other = create(b, "other", a.id());
        assertThat(idsFor(a)).containsExactly(first, second);
        assertThat(idsFor(b)).containsExactly(other);
    }

    @Test
    void otherUserCannotReadKnownIdAndGetsSameNotFoundAsMissingId() throws Exception {
        long id = create(a, "mine", b.id());
        assertSameNotFound(id, mvc.perform(get(PATH + "/{id}", id).header(HttpHeaders.AUTHORIZATION, b.bearer())),
                mvc.perform(get(PATH + "/{id}", MISSING_ID).header(HttpHeaders.AUTHORIZATION, b.bearer())));
    }

    @Test
    void otherUserCannotUpdateKnownIdAndOwnersRowIsUnchanged() throws Exception {
        long id = create(a, "mine", b.id());
        StoredPortfolio before = row(id);
        assertSameNotFound(id, update(b, id, CHANGE), update(b, MISSING_ID, CHANGE));
        assertThat(row(id)).isEqualTo(before);
        mvc.perform(get(PATH + "/{id}", id).header(HttpHeaders.AUTHORIZATION, a.bearer()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.name").value("mine"));
    }

    @Test
    void otherUserCannotDeleteKnownIdAndNoEventIsPublished() throws Exception {
        long id = create(a, "mine", b.id());
        StoredPortfolio before = row(id);
        clearInvocations(publisher);
        assertSameNotFound(id, remove(b, id), remove(b, MISSING_ID));
        assertThat(row(id)).isEqualTo(before);
        verifyNoInteractions(publisher);
    }

    @Test
    void ownerUpdatesAndDeletesAndEventSeesOnlyCommittedDeletion() throws Exception {
        long id = create(a, "mine", b.id());
        update(a, id, """
                {"name": "renamed"}
                """).andExpect(status().isOk()).andExpect(jsonPath("$.baseCurrency").value("RUB"));
        update(a, id, CHANGE).andExpect(status().isOk()).andExpect(jsonPath("$.baseCurrency").value("USD"));
        assertThat(row(id).name()).isEqualTo("changed");
        clearInvocations(publisher);
        doAnswer(invocation -> {
            assertThat(jdbc.sql("SELECT count(*) FROM portfolio WHERE id = :id")
                    .param("id", id).query(Long.class).single()).isZero();
            return null;
        }).when(publisher).publish(argThat(e -> e.eventType() == EventType.PORTFOLIO_DELETED));

        remove(a, id).andExpect(status().isNoContent());
        mvc.perform(get(PATH + "/{id}", id).header(HttpHeaders.AUTHORIZATION, a.bearer()))
                .andExpect(status().isNotFound());
        remove(a, id).andExpect(status().isNotFound());
        verify(publisher).publish(argThat(e -> e.eventType() == EventType.PORTFOLIO_DELETED && e.portfolioId() == id));
        verifyNoMoreInteractions(publisher);
    }

    @Test
    void unauthenticatedRequestsCannotAccessAnyDirectCrudRoute() throws Exception {
        mvc.perform(get(PATH)).andExpect(status().isUnauthorized());
        mvc.perform(get(PATH + "/{id}", MISSING_ID)).andExpect(status().isUnauthorized());
        mvc.perform(post(PATH).contentType(MediaType.APPLICATION_JSON).content(CHANGE))
                .andExpect(status().isUnauthorized());
        mvc.perform(put(PATH + "/{id}", MISSING_ID).contentType(MediaType.APPLICATION_JSON).content(CHANGE))
                .andExpect(status().isUnauthorized());
        mvc.perform(delete(PATH + "/{id}", MISSING_ID)).andExpect(status().isUnauthorized());
    }

    @Test
    void signedSubjectWithoutLocalUserCannotCreate() throws Exception {
        assertThat(jdbc.sql("DELETE FROM users WHERE id = :id").param("id", a.id()).update()).isEqualTo(1);
        mvc.perform(post(PATH).header(HttpHeaders.AUTHORIZATION, a.bearer())
                        .contentType(MediaType.APPLICATION_JSON).content(CHANGE))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(publisher);
    }

    @Test
    void oldTokenCannotReadPortfoliosOfNewAccountWithSameEmail() throws Exception {
        String email = emailOf(a);
        assertThat(jdbc.sql("DELETE FROM users WHERE id = :id").param("id", a.id()).update()).isEqualTo(1);
        Account replacement = register(email);
        assertThat(replacement.id()).isNotEqualTo(a.id());
        long id = create(replacement, "replacement portfolio", b.id());
        assertThat(row(id).ownerId()).isEqualTo(replacement.id());

        mvc.perform(get(PATH + "/{id}", id).header(HttpHeaders.AUTHORIZATION, replacement.bearer()))
                .andExpect(status().isOk());
        mvc.perform(get(PATH + "/{id}", id).header(HttpHeaders.AUTHORIZATION, a.bearer()))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void signedUserIdAndSubjectMustReferToSameLocalAccount() throws Exception {
        String inconsistentJwt = jwtService.issueToken(emailOf(a), b.id());
        mvc.perform(get(PATH).header(HttpHeaders.AUTHORIZATION, "Bearer " + inconsistentJwt))
                .andExpect(status().isUnauthorized());
    }

    private String emailOf(Account account) {
        return jdbc.sql("SELECT email FROM users WHERE id = :id").param("id", account.id())
                .query(String.class).single();
    }

    @Test
    void listsPositionsOnlyForOwnedPortfolio() throws Exception {
        long portfolioId = create(a, "positions portfolio", b.id());
        String positions = PATH + "/{id}/positions";
        mvc.perform(post(positions, portfolioId).header(HttpHeaders.AUTHORIZATION, a.bearer())
                        .contentType(MediaType.APPLICATION_JSON).content("""
                                {"ticker": "SBER", "quantity": "2", "averagePrice": "100"}
                                """))
                .andExpect(status().isCreated());
        mvc.perform(get(positions, portfolioId).header(HttpHeaders.AUTHORIZATION, a.bearer()))
                .andExpect(status().isOk()).andExpect(jsonPath("$[0].ticker").value("SBER"));
        var absent = mvc.perform(get(positions, MISSING_ID).header(HttpHeaders.AUTHORIZATION, b.bearer()))
                .andExpect(status().isNotFound()).andReturn();
        var foreign = mvc.perform(get(positions, portfolioId).header(HttpHeaders.AUTHORIZATION, b.bearer()))
                .andExpect(status().isNotFound()).andReturn();
        assertThat(body(foreign).get("status")).isEqualTo(body(absent).get("status"));
        assertThat(body(foreign).get("message").asString().replace(Long.toString(portfolioId), "<id>"))
                .isEqualTo(body(absent).get("message").asString().replace(Long.toString(MISSING_ID), "<id>"));
    }

    private static final String NEW_POSITION = """
            {"ticker": "GAZP", "quantity": "3", "averagePrice": "105"}
            """;
    private static final String CHANGE_POSITION = """
            {"quantity": "7", "averagePrice": "120"}
            """;
    private static final String BUY = """
            {"type": "BUY", "ticker": "SBER", "quantity": "2", "price": "100"}
            """;
    private static final String CHANGE_BUY = """
            {"type": "BUY", "ticker": "SBER", "quantity": "7", "price": "120"}
            """;

    @ParameterizedTest
    @EnumSource(value = ChildRequest.class, names = {"DETAIL", "CREATE", "UPDATE", "DELETE"})
    void foreignPositionRoutesMatchMissingPortfolio(ChildRequest operation) throws Exception {
        long portfolioId = create(a, "positions portfolio", b.id());
        long position = seedPosition(portfolioId);
        String before = ledgerState(portfolioId);
        clearInvocations(publisher);
        var missing = childRequest(b, MISSING_ID, position, "positions", operation, NEW_POSITION, CHANGE_POSITION);
        var foreign = childRequest(b, portfolioId, position, "positions", operation, NEW_POSITION, CHANGE_POSITION);
        assertNestedNotFound(foreign, missing, portfolioId, MISSING_ID);
        assertThat(ledgerState(portfolioId)).isEqualTo(before);
        verifyNoInteractions(publisher);
    }

    @ParameterizedTest
    @EnumSource(ChildRequest.class)
    void foreignTransactionRoutesMatchMissingPortfolio(ChildRequest operation) throws Exception {
        long portfolioId = create(a, "transactions portfolio", b.id());
        long transaction = seedTransaction(portfolioId);
        String before = ledgerState(portfolioId);
        clearInvocations(publisher);
        var missing = childRequest(b, MISSING_ID, transaction, "transactions", operation, BUY, CHANGE_BUY);
        var foreign = childRequest(b, portfolioId, transaction, "transactions", operation, BUY, CHANGE_BUY);
        assertNestedNotFound(foreign, missing, portfolioId, MISSING_ID);
        assertThat(ledgerState(portfolioId)).isEqualTo(before);
        verifyNoInteractions(publisher);
    }

    @ParameterizedTest
    @EnumSource(value = ChildRequest.class, names = {"DETAIL", "UPDATE", "DELETE"})
    void ownParentCannotBeUsedWithAnotherPortfoliosChildId(ChildRequest operation) throws Exception {
        long ownerPortfolio = create(a, "portfolio A", b.id());
        long otherPortfolio = create(b, "portfolio B", a.id());
        long position = seedPosition(ownerPortfolio);
        long transaction = seedTransaction(ownerPortfolio);
        String beforeA = ledgerState(ownerPortfolio);
        String beforeB = ledgerState(otherPortfolio);
        clearInvocations(publisher);

        var missingPosition = childRequest(b, otherPortfolio, MISSING_ID, "positions", operation, NEW_POSITION, CHANGE_POSITION);
        var foreignPosition = childRequest(b, otherPortfolio, position, "positions", operation, NEW_POSITION, CHANGE_POSITION);
        assertNestedNotFound(foreignPosition, missingPosition, position, MISSING_ID);
        var missingTransaction = childRequest(b, otherPortfolio, MISSING_ID, "transactions", operation, BUY, CHANGE_BUY);
        var foreignTransaction = childRequest(b, otherPortfolio, transaction, "transactions", operation, BUY, CHANGE_BUY);
        assertNestedNotFound(foreignTransaction, missingTransaction, transaction, MISSING_ID);
        assertThat(ledgerState(ownerPortfolio)).isEqualTo(beforeA);
        assertThat(ledgerState(otherPortfolio)).isEqualTo(beforeB);
        verifyNoInteractions(publisher);
    }

    @ParameterizedTest
    @ValueSource(strings = {"metrics", "value-history", "dividend-calendar"})
    void analyticsRequirePortfolioOwnership(String route) throws Exception {
        long portfolioId = create(a, "analytics portfolio", b.id());
        seedTransaction(portfolioId);
        String path = PATH + "/{id}/" + route;
        mvc.perform(get(path, portfolioId).header(HttpHeaders.AUTHORIZATION, a.bearer()))
                .andExpect(status().isOk());
        var absent = mvc.perform(get(path, MISSING_ID).header(HttpHeaders.AUTHORIZATION, b.bearer()));
        var foreign = mvc.perform(get(path, portfolioId).header(HttpHeaders.AUTHORIZATION, b.bearer()));
        assertNestedNotFound(foreign, absent, portfolioId, MISSING_ID);
    }

    @Test
    void unknownOrInconsistentPrincipalCannotReadNestedResource() throws Exception {
        long portfolioId = create(b, "portfolio B", a.id());
        String path = PATH + "/{id}/transactions";
        String inconsistent = jwtService.issueToken(emailOf(a), b.id());
        mvc.perform(get(path, portfolioId).header(HttpHeaders.AUTHORIZATION, "Bearer " + inconsistent))
                .andExpect(status().isUnauthorized());
        assertThat(jdbc.sql("DELETE FROM users WHERE id = :id").param("id", a.id()).update()).isEqualTo(1);
        mvc.perform(get(path, portfolioId).header(HttpHeaders.AUTHORIZATION, a.bearer()))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void ownerCanReadUpdateAndRemoveNestedResources() throws Exception {
        long portfolioId = create(a, "owner portfolio", b.id());
        long position = seedPosition(portfolioId);
        long transaction = seedTransaction(portfolioId);
        childRequest(a, portfolioId, position, "positions", ChildRequest.DETAIL, NEW_POSITION, CHANGE_POSITION)
                .andExpect(status().isOk()).andExpect(jsonPath("$.id").value(position));
        childRequest(a, portfolioId, position, "positions", ChildRequest.UPDATE, NEW_POSITION, CHANGE_POSITION)
                .andExpect(status().isOk()).andExpect(jsonPath("$.quantity").value(7));
        childRequest(a, portfolioId, position, "positions", ChildRequest.DELETE, NEW_POSITION, CHANGE_POSITION)
                .andExpect(status().isNoContent());
        childRequest(a, portfolioId, transaction, "transactions", ChildRequest.LIST, BUY, CHANGE_BUY)
                .andExpect(status().isOk()).andExpect(jsonPath("$[0].id").value(transaction));
        childRequest(a, portfolioId, transaction, "transactions", ChildRequest.DETAIL, BUY, CHANGE_BUY)
                .andExpect(status().isOk()).andExpect(jsonPath("$.id").value(transaction));
        childRequest(a, portfolioId, transaction, "transactions", ChildRequest.UPDATE, BUY, CHANGE_BUY)
                .andExpect(status().isOk()).andExpect(jsonPath("$.quantity").value(7));
        childRequest(a, portfolioId, transaction, "transactions", ChildRequest.DELETE, BUY, CHANGE_BUY)
                .andExpect(status().isNoContent());
        assertThat(ledgerState(portfolioId)).isEqualTo(ledgerState(MISSING_ID));
    }

    @Test
    void authenticationIsRequiredOnAllNestedRoutes() throws Exception {
        for (var operation : ChildRequest.values()) {
            childRequest(null, MISSING_ID, MISSING_ID, "positions", operation, NEW_POSITION, CHANGE_POSITION)
                    .andExpect(status().isUnauthorized());
            childRequest(null, MISSING_ID, MISSING_ID, "transactions", operation, BUY, CHANGE_BUY)
                    .andExpect(status().isUnauthorized());
        }
        for (String route : List.of("metrics", "value-history", "dividend-calendar")) {
            mvc.perform(get(PATH + "/{id}/" + route, MISSING_ID)).andExpect(status().isUnauthorized());
        }
    }

    private ResultActions childRequest(Account account, long parent, long child, String resource,
                                       ChildRequest operation, String createPayload, String updatePayload) throws Exception {
        String collection = PATH + "/{parent}/" + resource;
        String detail = collection + "/{child}";
        var request = switch (operation) {
            case LIST -> get(collection, parent);
            case DETAIL -> get(detail, parent, child);
            case CREATE -> post(collection, parent).contentType(MediaType.APPLICATION_JSON).content(createPayload);
            case UPDATE -> put(detail, parent, child).contentType(MediaType.APPLICATION_JSON).content(updatePayload);
            case DELETE -> delete(detail, parent, child);
        };
        if (account != null) {
            request.header(HttpHeaders.AUTHORIZATION, account.bearer());
        }
        return mvc.perform(request);
    }

    private long seedPosition(long portfolioId) throws Exception {
        return body(childRequest(a, portfolioId, 0, "positions", ChildRequest.CREATE, NEW_POSITION, CHANGE_POSITION)
                .andExpect(status().isCreated()).andReturn()).get("id").asLong();
    }

    private long seedTransaction(long portfolioId) throws Exception {
        return body(childRequest(a, portfolioId, 0, "transactions", ChildRequest.CREATE, BUY, CHANGE_BUY)
                .andExpect(status().isCreated()).andReturn()).get("id").asLong();
    }

    private String ledgerState(long portfolioId) {
        return jdbc.sql("""
                SELECT jsonb_build_array(
                    (SELECT jsonb_agg(to_jsonb(p) ORDER BY p.id) FROM position p WHERE p.portfolio_id = :id),
                    (SELECT jsonb_agg(to_jsonb(t) ORDER BY t.id) FROM transactions t WHERE t.portfolio_id = :id),
                    (SELECT jsonb_agg(to_jsonb(d) ORDER BY d.id) FROM dividend_events d WHERE d.portfolio_id = :id)
                )::text
                """).param("id", portfolioId).query(String.class).single();
    }

    private void assertNestedNotFound(ResultActions foreign, ResultActions missing, long foreignId, long missingId)
            throws Exception {
        JsonNode absent = body(missing.andExpect(status().isNotFound()).andReturn());
        JsonNode denied = body(foreign.andExpect(status().isNotFound()).andReturn());
        assertThat(denied.get("status")).isEqualTo(absent.get("status"));
        assertThat(denied.get("error")).isEqualTo(absent.get("error"));
        assertThat(denied.get("fieldErrors")).isEqualTo(absent.get("fieldErrors"));
        assertThat(denied.get("message").asString().replaceFirst("id=" + foreignId + "(?![0-9])", "id=<id>"))
                .isEqualTo(absent.get("message").asString().replaceFirst("id=" + missingId + "(?![0-9])", "id=<id>"));
    }

    private enum ChildRequest { LIST, DETAIL, CREATE, UPDATE, DELETE }

    private long create(Account account, String name, long untrustedOwner) throws Exception {
        MvcResult result = mvc.perform(post(PATH).header(HttpHeaders.AUTHORIZATION, account.bearer())
                        .header("X-User-Id", untrustedOwner)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name": "%s", "ownerId": %d}
                                """.formatted(name, untrustedOwner)))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.ownerId").doesNotExist()).andReturn();
        return body(result).get("id").asLong();
    }

    private List<Long> idsFor(Account account) throws Exception {
        MvcResult result = mvc.perform(get(PATH).header(HttpHeaders.AUTHORIZATION, account.bearer()))
                .andExpect(status().isOk()).andReturn();
        var ids = new ArrayList<Long>();
        for (JsonNode item : body(result)) {
            ids.add(item.get("id").asLong());
        }
        return ids;
    }

    private ResultActions update(Account account, long id, String payload) throws Exception {
        return mvc.perform(put(PATH + "/{id}", id).header(HttpHeaders.AUTHORIZATION, account.bearer())
                .contentType(MediaType.APPLICATION_JSON).content(payload));
    }

    private ResultActions remove(Account account, long id) throws Exception {
        return mvc.perform(delete(PATH + "/{id}", id).header(HttpHeaders.AUTHORIZATION, account.bearer()));
    }

    private void assertSameNotFound(long id, ResultActions foreign, ResultActions missing) throws Exception {
        JsonNode denied = body(foreign.andExpect(status().isNotFound()).andReturn());
        JsonNode absent = body(missing.andExpect(status().isNotFound()).andReturn());
        assertThat(denied.get("path").asString()).isEqualTo(PATH + "/" + id);
        assertThat(absent.get("path").asString()).isEqualTo(PATH + "/" + MISSING_ID);
        assertThat(denied.get("status")).isEqualTo(absent.get("status"));
        assertThat(denied.get("error")).isEqualTo(absent.get("error"));
        assertThat(denied.get("message").asString().replace(Long.toString(id), "<id>"))
                .isEqualTo(absent.get("message").asString().replace(Long.toString(MISSING_ID), "<id>"));
        assertThat(denied.get("fieldErrors")).isEqualTo(absent.get("fieldErrors"));
    }

    private StoredPortfolio row(long id) {
        // Row-to-JSON keeps the same assertion executable on the V3 RED baseline.
        return jdbc.sql("""
                SELECT (to_jsonb(p) ->> 'owner_id')::bigint AS owner_id, name, base_currency
                FROM portfolio p WHERE id = :id
                """).param("id", id).query((rs, n) -> new StoredPortfolio(
                rs.getObject("owner_id", Long.class), rs.getString("name"), rs.getString("base_currency"))).single();
    }

    private Account register() throws Exception {
        return register(UUID.randomUUID() + "@example.test");
    }

    private Account register(String email) throws Exception {
        MvcResult result = mvc.perform(post("/api/auth/register").contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email": "%s", "password": "fixture-only-passphrase"}
                                """.formatted(email)))
                .andExpect(status().isCreated()).andReturn();
        JsonNode account = body(result);
        return new Account(account.get("userId").asLong(), "Bearer " + account.get("accessToken").asString());
    }

    private JsonNode body(MvcResult result) throws Exception {
        return json.readTree(result.getResponse().getContentAsByteArray());
    }

    private record Account(long id, String bearer) {}
    private record StoredPortfolio(Long ownerId, String name, String currency) {}
}
