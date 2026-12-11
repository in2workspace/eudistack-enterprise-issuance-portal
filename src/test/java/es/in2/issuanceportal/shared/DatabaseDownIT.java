package es.in2.issuanceportal.shared;

import es.in2.issuanceportal.TestcontainersConfiguration;
import es.in2.issuanceportal.shared.security.HolderRefs;
import es.in2.issuanceportal.shared.security.TestHolder;
import es.in2.issuanceportal.shared.security.VerifierTokensConfiguration;
import es.in2.issuanceportal.shared.tenant.TenantId;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.testcontainers.containers.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * ES-04: with PostgreSQL down every API path answers 503 {@code service_unavailable}. Runs on its own
 * container, which the test stops, so it never touches the database of the other tests.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(VerifierTokensConfiguration.class)
@DirtiesContext
class DatabaseDownIT {

    private static final String CONTEXT = "/issuance-portal";
    private static final String JOURNEY = CONTEXT + "/api/v1/journey";
    private static final String CONFIG = CONTEXT + "/api/v1/config";
    private static final String INCIDENTS = CONTEXT + "/api/v1/incidents";

    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine")
            .withInitScript("db/tenant-registry.sql");

    static {
        POSTGRES.start();
    }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", () -> TestcontainersConfiguration.APP_USER);
        registry.add("spring.datasource.password", () -> TestcontainersConfiguration.APP_PASSWORD);
        registry.add("spring.flyway.url", POSTGRES::getJdbcUrl);
        registry.add("spring.flyway.user", () -> TestcontainersConfiguration.FLYWAY_USER);
        registry.add("spring.flyway.password", () -> TestcontainersConfiguration.FLYWAY_PASSWORD);
        registry.add("spring.datasource.hikari.connection-timeout", () -> "1000");
    }

    @Autowired
    private MockMvc mvc;
    @Autowired
    private HolderRefs holderRefs;

    @Test
    @DisplayName("EUD-275 ES-04, EUD-276 ES-05 — api_databaseDown_returns503ServiceUnavailable")
    void api_databaseDown_returns503ServiceUnavailable() throws Exception {
        // The SDK's tenant filter now holds the active tenants for 60 s: every request below passes it.
        TestHolder holder = TestHolder.of(new TenantId("sandbox"), holderRefs);
        mvc.perform(post("sandbox").with(holder.token())).andExpect(status().isCreated());

        POSTGRES.stop();

        // Transaction path: the tenant is cached, the service's transaction cannot open.
        assertServiceUnavailable(mvc.perform(get("sandbox").with(holder.token())).andReturn());
        MvcResult start = mvc.perform(post("sandbox").with(holder.token())).andReturn();
        assertServiceUnavailable(start);
        assertThat(start.getResponse().getHeader(HttpHeaders.SET_COOKIE)).isNull();
        // Another tenant, also past the filter: its first transaction cannot open either. An unreadable registry in
        // the filter answers the SDK's own 503 (EUD-381 ES-02), tested in the SDK.
        assertServiceUnavailable(mvc.perform(get("kpmg")).andReturn());
        // EUD-276 ES-05: the portal configuration cannot be read, for GET /config nor for an incident.
        assertServiceUnavailable(mvc.perform(MockMvcRequestBuilders.get(CONFIG).contextPath(CONTEXT)
                .with(request -> {
                    request.setServerName("sandbox.127.0.0.1.nip.io");
                    return request;
                })).andReturn());
        assertServiceUnavailable(mvc.perform(MockMvcRequestBuilders.post(INCIDENTS).contextPath(CONTEXT)
                .contentType("application/json")
                .content("{\"name\": \"Ana\", \"email\": \"ana@example.org\", \"type\": \"other\", "
                        + "\"subject\": \"S\", \"description\": \"D\"}")
                .with(request -> {
                    request.setServerName("sandbox.127.0.0.1.nip.io");
                    return request;
                })).andReturn());
    }

    private static void assertServiceUnavailable(MvcResult result) throws Exception {
        assertThat(result.getResponse().getStatus()).isEqualTo(503);
        assertThat(result.getResponse().getContentType()).startsWith("application/problem+json");
        content().json("{\"type\":\"service_unavailable\",\"status\":503}").match(result);
        jsonPath("$.detail").doesNotExist().match(result);
    }

    private static MockHttpServletRequestBuilder post(String tenant) {
        return MockMvcRequestBuilders.post(JOURNEY).contextPath(CONTEXT)
                .with(request -> {
                    request.setServerName(tenant + ".127.0.0.1.nip.io");
                    return request;
                });
    }

    private static MockHttpServletRequestBuilder get(String tenant) {
        return MockMvcRequestBuilders.get(JOURNEY).contextPath(CONTEXT)
                .with(request -> {
                    request.setServerName(tenant + ".127.0.0.1.nip.io");
                    return request;
                });
    }
}
