package es.in2.issuanceportal.journey.infrastructure.web;

import es.in2.issuanceportal.RecordedAudit;
import es.in2.issuanceportal.TestcontainersConfiguration;
import es.in2.issuanceportal.journey.application.port.IncidentAuditTrail;
import es.in2.issuanceportal.journey.application.port.IncidentDeliveryException;
import es.in2.issuanceportal.journey.application.port.IncidentMailer;
import es.in2.issuanceportal.journey.application.port.IncidentMessage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.matchesPattern;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@code POST /incidents} end to end, against PostgreSQL: the incident scenarios of ac.md. The mailer is
 * replaced so the message that would be sent can be checked, and made to fail.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
@ExtendWith(OutputCaptureExtension.class)
class IncidentApiIT {

    private static final String CONTEXT = "/issuance-portal";
    private static final String INCIDENTS = CONTEXT + "/api/v1/incidents";
    private static final String SANDBOX_HOST = "sandbox.127.0.0.1.nip.io";
    private static final String KPMG_HOST = "kpmg.127.0.0.1.nip.io";
    private static final AtomicInteger NEXT_ADDRESS = new AtomicInteger();

    private static final String CONFIG_JSON = """
            {
              "texts": {},
              "legal_links": {},
              "support": {"email": "%s", "response_time": "%s"},
              "wallet_url": "https://sandbox.stg.eudistack.net/wallet"
            }""";

    private static final String VALID = """
            {"name": "Ana García", "email": "ana@example.org", "phone": "600 111 222", "type": "access",
             "subject": "No puedo entrar", "description": "Tras identificarme vuelvo al inicio."}""";

    @Autowired
    private MockMvc mvc;
    @Autowired
    private JdbcClient jdbc;
    @Autowired
    private MeterRegistry meters;
    @MockitoBean
    private IncidentMailer mailer;
    @MockitoSpyBean
    private IncidentAuditTrail trail;

    /** The container is shared with the other integration tests, which expect no configuration. */
    @AfterEach
    void clearRows() {
        jdbc.sql("DELETE FROM \"sandbox_issuance_portal\".portal_config").update();
        jdbc.sql("DELETE FROM \"kpmg_issuance_portal\".portal_config").update();
    }

    @Test
    @DisplayName("AC-04 — postIncident_validIncident_mailsSupportWithHolderAsReplyToAndReturnsResponseTime")
    void postIncident_validIncident_mailsSupportWithHolderAsReplyToAndReturnsResponseTime() throws Exception {
        configure("sandbox", "soporte@sandbox.example.org", "48 horas");

        mvc.perform(post(VALID))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.response_time").value("48 horas"));

        IncidentMessage message = sentMessage();
        assertThat(message.to()).isEqualTo("soporte@sandbox.example.org");
        assertThat(message.replyTo()).isEqualTo("ana@example.org");
        assertThat(message.subject()).isEqualTo("[Incidencia] Problema de acceso: No puedo entrar");
        assertThat(message.body()).contains("Ana García", "600 111 222", "Tras identificarme vuelvo al inicio.");
    }

    @Test
    @DisplayName("AC-09 — postIncident_twoTenants_eachReachesItsOwnSupport")
    void postIncident_twoTenants_eachReachesItsOwnSupport() throws Exception {
        configure("sandbox", "soporte@sandbox.example.org", "48 horas");
        configure("kpmg", "soporte@kpmg.example.org", "24 horas");

        mvc.perform(post(VALID, SANDBOX_HOST)).andExpect(jsonPath("$.response_time").value("48 horas"));
        mvc.perform(post(VALID, KPMG_HOST)).andExpect(jsonPath("$.response_time").value("24 horas"));

        ArgumentCaptor<IncidentMessage> sent = ArgumentCaptor.forClass(IncidentMessage.class);
        verify(mailer, times(2)).send(sent.capture());
        assertThat(sent.getAllValues()).extracting(IncidentMessage::to)
                .containsExactly("soporte@sandbox.example.org", "soporte@kpmg.example.org");
    }

    @Test
    @DisplayName("AC-07, NFR-2 — postIncident_sent_tracesWithoutContentAndStoresNothing")
    void postIncident_sent_tracesWithoutContentAndStoresNothing(CapturedOutput output) throws Exception {
        configure("sandbox", "soporte@sandbox.example.org", "48 horas");

        mvc.perform(post(VALID)).andExpect(status().isAccepted());

        List<IncidentAuditTrail.Event> traced = RecordedAudit.events(trail, IncidentAuditTrail.Event.class);
        assertThat(traced).singleElement().satisfies(event -> {
            assertThat(event.outcome()).isEqualTo(IncidentAuditTrail.Outcome.SENT);
            assertThat(event.type().code()).isEqualTo("access");
        });
        assertThat(output.getAll() + traced).doesNotContain("Ana García", "ana@example.org", "600 111 222",
                "No puedo entrar", "Tras identificarme vuelvo al inicio.");
        assertThat(jdbc.sql("SELECT table_name FROM information_schema.tables "
                        + "WHERE table_schema = 'sandbox_issuance_portal' AND table_name <> 'flyway_schema_history'")
                .query(String.class).list())
                .containsExactlyInAnyOrder("journey", "journey_issuance", "journey_session", "shedlock", "portal_config");
    }

    @Test
    @DisplayName("ES-03, AC-06 — postIncident_failedDeliveries_doNotCountForTheLimit")
    void postIncident_failedDeliveries_doNotCountForTheLimit() throws Exception {
        configure("sandbox", "soporte@sandbox.example.org", "48 horas");
        String address = "203.0.113.77";
        doThrow(new IncidentDeliveryException("SES Throttling")).when(mailer).send(any());
        for (int i = 0; i < 5; i++) {
            mvc.perform(from(post(VALID), address)).andExpect(status().isServiceUnavailable());
        }
        doNothing().when(mailer).send(any());

        mvc.perform(from(post(VALID), address)).andExpect(status().isAccepted());
    }

    @Test
    @DisplayName("ES-03 — postIncident_deliveryFails_isUnavailableAndTracedAsFailedWithoutContent")
    void postIncident_deliveryFails_isUnavailableAndTracedAsFailedWithoutContent(CapturedOutput output) throws Exception {
        configure("sandbox", "soporte@sandbox.example.org", "48 horas");
        doThrow(new IncidentDeliveryException("SMTP MailSendException")).when(mailer).send(any());

        mvc.perform(post(VALID))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.type").value("service_unavailable"));

        List<IncidentAuditTrail.Event> traced = RecordedAudit.events(trail, IncidentAuditTrail.Event.class);
        assertThat(traced).singleElement().satisfies(event -> {
            assertThat(event.outcome()).isEqualTo(IncidentAuditTrail.Outcome.FAILED);
            assertThat(event.reason()).hasValueSatisfying(reason -> assertThat(reason).contains("MailSendException"));
        });
        assertThat(output.getAll() + traced).doesNotContain("Ana García", "ana@example.org", "No puedo entrar");
    }

    @Test
    @DisplayName("ES-04 — postIncident_tenantWithoutSupportEmail_isUnavailableAndSendsNothing")
    void postIncident_tenantWithoutSupportEmail_isUnavailableAndSendsNothing() throws Exception {
        jdbc.sql("INSERT INTO \"sandbox_issuance_portal\".portal_config (tenant, config) VALUES ('sandbox', CAST(:config AS jsonb))")
                .param("config", """
                        {"texts": {}, "legal_links": {}, "support": {"phone": "900 000 000"},
                         "wallet_url": "https://sandbox.stg.eudistack.net/wallet"}""")
                .update();

        mvc.perform(post(VALID))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.type").value("service_unavailable"));
        verify(mailer, never()).send(any());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"email\": \"ana@example.org\", \"type\": \"access\", \"subject\": \"S\", \"description\": \"D\"}",
            "{\"name\": \"Ana\", \"email\": \"ana-at-example\", \"type\": \"access\", \"subject\": \"S\", \"description\": \"D\"}",
            "{\"name\": \"Ana\", \"email\": \"\\\"x,victim@a.com\\\"@evil.com\", \"type\": \"access\", \"subject\": \"S\", \"description\": \"D\"}",
            "{\"name\": \"Ana\", \"email\": \"ana@localhost\", \"type\": \"access\", \"subject\": \"S\", \"description\": \"D\"}",
            "{\"name\": \"Ana\", \"email\": \"anñ@example.org\", \"type\": \"access\", \"subject\": \"S\", \"description\": \"D\"}",
            "{\"name\": \"Ana\", \"email\": \"ana@example.org\", \"type\": \"billing\", \"subject\": \"S\", \"description\": \"D\"}",
            "{\"name\": \"Ana\", \"email\": \"ana@example.org\", \"type\": \"access\", \"subject\": \" \", \"description\": \"D\"}",
            "{\"name\": \"Ana\", \"email\": \"ana@example.org\", \"phone\": \"0123456789012345678901234567890\", \"type\": \"access\", \"subject\": \"S\", \"description\": \"D\"}",
            "not json"})
    @DisplayName("AC-05, ES-02 — postIncident_missingOrMalformedField_isBadRequestAndSendsNothing")
    void postIncident_missingOrMalformedField_isBadRequestAndSendsNothing(String body) throws Exception {
        configure("sandbox", "soporte@sandbox.example.org", "48 horas");

        mvc.perform(post(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.type").value("bad_request"));
        verify(mailer, never()).send(any());
    }

    @Test
    @DisplayName("ES-02 — postIncident_descriptionLongerThanContract_isBadRequest")
    void postIncident_descriptionLongerThanContract_isBadRequest() throws Exception {
        configure("sandbox", "soporte@sandbox.example.org", "48 horas");
        String body = VALID.replace("Tras identificarme vuelvo al inicio.", "x".repeat(5001));

        mvc.perform(post(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("Invalid fields: description"));
    }

    @Test
    @DisplayName("AC-06, EC-04 — postIncident_sixthWithinAnHourFromSameAddress_isTooManyRequests")
    void postIncident_sixthWithinAnHourFromSameAddress_isTooManyRequests(CapturedOutput output) throws Exception {
        configure("sandbox", "soporte@sandbox.example.org", "48 horas");
        String address = "203.0.113.66";
        mvc.perform(from(post("{}"), address)).andExpect(status().isBadRequest());
        for (int i = 0; i < 5; i++) {
            mvc.perform(from(post(VALID), address)).andExpect(status().isAccepted());
        }

        mvc.perform(from(post(VALID), address))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string(HttpHeaders.RETRY_AFTER, matchesPattern("3[5-6][0-9][0-9]")))
                .andExpect(jsonPath("$.type").value("too_many_requests"));
        verify(mailer, times(5)).send(any());
        assertThat(output.getAll()).contains("rate.limit.exceeded", "sandbox", "203.0.113.66");
        assertThat(meters.counter("issuance_portal.incidents.rate_limited", "tenant", "sandbox").count())
                .isGreaterThanOrEqualTo(1);
        mvc.perform(post(VALID)).andExpect(status().isAccepted());
    }

    @Test
    @DisplayName("AC-01 — postIncident_tenantWithoutConfiguration_isConfigUnavailable")
    void postIncident_tenantWithoutConfiguration_isConfigUnavailable() throws Exception {
        mvc.perform(post(VALID))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.type").value("config_unavailable"));
        verify(mailer, never()).send(any());
    }

    private IncidentMessage sentMessage() {
        ArgumentCaptor<IncidentMessage> sent = ArgumentCaptor.forClass(IncidentMessage.class);
        verify(mailer).send(sent.capture());
        return sent.getValue();
    }

    private void configure(String tenant, String supportEmail, String responseTime) {
        jdbc.sql("INSERT INTO \"" + tenant + "_issuance_portal\".portal_config (tenant, config) "
                        + "VALUES (:tenant, CAST(:config AS jsonb)) ON CONFLICT (tenant) DO UPDATE SET config = EXCLUDED.config")
                .param("tenant", tenant)
                .param("config", CONFIG_JSON.formatted(supportEmail, responseTime))
                .update();
    }

    private static MockHttpServletRequestBuilder post(String body) {
        return post(body, SANDBOX_HOST);
    }

    /**
     * Each request comes from its own address unless a test sets one: the rate limiter is shared by every
     * test in the context.
     */
    private static MockHttpServletRequestBuilder post(String body, String host) {
        String address = "10.0.0." + NEXT_ADDRESS.incrementAndGet() % 250;
        return MockMvcRequestBuilders.post(INCIDENTS)
                .contextPath(CONTEXT)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body)
                .with(request -> {
                    request.setServerName(host);
                    request.setRemoteAddr(address);
                    return request;
                });
    }

    private static MockHttpServletRequestBuilder from(MockHttpServletRequestBuilder request, String address) {
        return request.with(r -> {
            r.setRemoteAddr(address);
            return r;
        });
    }
}
