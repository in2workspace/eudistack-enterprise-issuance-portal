package es.in2.issuanceportal.journey.infrastructure.issuer;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.github.tomakehurst.wiremock.http.Fault;
import es.in2.issuanceportal.MutableClock;
import es.in2.issuanceportal.journey.InMemorySystemTokenProvider;
import es.in2.issuanceportal.journey.application.port.IssuanceApi;
import es.in2.issuanceportal.shared.tenant.PublicHostProperties;
import es.in2.issuanceportal.shared.tenant.TenantId;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

/** The status check of an issuance process against a simulated Issuer. */
class LifeCycleStatusApiIT {

    private static final TenantId SANDBOX = new TenantId("sandbox");
    private static final UUID PROCESS = UUID.fromString("0b3c4d5e-6f70-4812-9a3b-4c5d6e7f8091");
    private static final String PATH = "/issuer/api/v1/issuances/" + PROCESS;
    private static final int CIRCUIT_CALLS = 4;

    private WireMockServer issuer;
    private InMemorySystemTokenProvider tokens;
    private IssuanceApi api;

    @BeforeEach
    void setUp() {
        issuer = new WireMockServer(WireMockConfiguration.options().dynamicPort());
        issuer.start();
        MutableClock clock = new MutableClock(Instant.parse("2026-11-05T10:00:00Z"));
        tokens = new InMemorySystemTokenProvider(clock);
        IssuerApiProperties properties = new IssuerApiProperties("http://localhost:" + issuer.port() + "/issuer",
                Duration.ofMillis(500), Duration.ofMillis(1), false, 20, 50, CIRCUIT_CALLS, Duration.ofSeconds(30));
        api = new IssuerApiConfiguration().issuanceApi(properties,
                new PublicHostProperties("{tenant}.127.0.0.1.nip.io:4443"), tokens, clock);
    }

    @AfterEach
    void tearDown() {
        issuer.stop();
    }

    private void answers(ResponseDefinitionBuilder response) {
        issuer.stubFor(get(urlEqualTo(PATH)).willReturn(response));
    }

    private static ResponseDefinitionBuilder detail(String status) {
        return aResponse().withStatus(200).withHeader("Content-Type", "application/json")
                .withBody("{\"life_cycle_status\":\"" + status + "\",\"other\":\"ignored\"}");
    }

    private int requests() {
        return issuer.findAll(getRequestedFor(anyUrl())).size();
    }

    @Test
    @DisplayName("lifeCycleStatus_2xx_isTheStatusAskedAsSystemForTheTenant")
    void lifeCycleStatus_2xx_isTheStatusAskedAsSystemForTheTenant() {
        answers(detail("VALID"));

        assertThat(api.lifeCycleStatus(SANDBOX, PROCESS)).contains("VALID");

        assertThat(issuer.findAll(getRequestedFor(anyUrl()))).singleElement().satisfies(sent -> {
            assertThat(sent.getUrl()).isEqualTo(PATH);
            assertThat(sent.getHeader("Authorization")).isEqualTo("Bearer token-1");
            assertThat(sent.getHeader("X-Tenant")).isEqualTo("sandbox");
            assertThat(sent.getHeader("X-Forwarded-Host")).isEqualTo("sandbox.127.0.0.1.nip.io:4443");
            assertThat(sent.getHeader("X-Forwarded-Proto")).isEqualTo("https");
        });
    }

    @Test
    @DisplayName("lifeCycleStatus_401_isUnknownAndInvalidatesTheSystemToken")
    void lifeCycleStatus_401_isUnknownAndInvalidatesTheSystemToken() {
        answers(aResponse().withStatus(401));

        assertThat(api.lifeCycleStatus(SANDBOX, PROCESS)).isEmpty();

        assertThat(tokens.invalidations()).containsExactly(SANDBOX);
    }

    @Test
    @DisplayName("lifeCycleStatus_slowIssuer_isUnknown")
    void lifeCycleStatus_slowIssuer_isUnknown() {
        answers(detail("VALID").withFixedDelay(2_000));

        assertThat(api.lifeCycleStatus(SANDBOX, PROCESS)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(ints = {500, 503})
    @DisplayName("lifeCycleStatus_serverErrors_openTheStatusCircuit")
    void lifeCycleStatus_serverErrors_openTheStatusCircuit(int status) {
        answers(aResponse().withStatus(status));

        for (int i = 0; i < CIRCUIT_CALLS + 2; i++) {
            assertThat(api.lifeCycleStatus(SANDBOX, PROCESS)).isEmpty();
        }

        assertThat(requests()).isEqualTo(CIRCUIT_CALLS);
    }

    @Test
    @DisplayName("lifeCycleStatus_networkErrors_openTheStatusCircuit")
    void lifeCycleStatus_networkErrors_openTheStatusCircuit() {
        answers(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER));

        for (int i = 0; i < CIRCUIT_CALLS + 2; i++) {
            assertThat(api.lifeCycleStatus(SANDBOX, PROCESS)).isEmpty();
        }

        // The JDK client may repeat a GET on a reset connection by itself: only the two refused calls must not show.
        int reached = requests();
        api.lifeCycleStatus(SANDBOX, PROCESS);
        assertThat(requests()).isEqualTo(reached);
    }

    @Test
    @DisplayName("lifeCycleStatus_clientErrors_neverOpenTheCircuit")
    void lifeCycleStatus_clientErrors_neverOpenTheCircuit() {
        answers(aResponse().withStatus(404));

        for (int i = 0; i < CIRCUIT_CALLS + 2; i++) {
            assertThat(api.lifeCycleStatus(SANDBOX, PROCESS)).isEmpty();
        }

        assertThat(requests()).isEqualTo(CIRCUIT_CALLS + 2);
    }
}
