package es.in2.issuanceportal.authenticsource.infrastructure.web;

import es.in2.issuanceportal.AdminDatabase;
import es.in2.issuanceportal.RecordedAudit;
import es.in2.issuanceportal.TestcontainersConfiguration;
import es.in2.issuanceportal.authenticsource.application.port.AuthenticSourceAuditTrail;
import es.in2.issuanceportal.authenticsource.application.port.AuthenticSourceAuditTrail.Event;
import es.in2.issuanceportal.authenticsource.application.port.AuthenticSourceAuditTrail.Result;
import es.in2.issuanceportal.authenticsource.domain.NotConfirmedReason;
import es.in2.issuanceportal.authenticsource.domain.RequestStatus;
import es.in2.issuanceportal.session.api.HolderIdentity;
import es.in2.issuanceportal.session.api.IdentifierType;
import es.in2.issuanceportal.session.api.JourneySessions;
import es.in2.issuanceportal.session.api.PersonalIdentifier;
import es.in2.issuanceportal.session.api.Section;
import es.in2.issuanceportal.shared.security.HolderRefs;
import es.in2.issuanceportal.shared.security.TestHolder;
import es.in2.issuanceportal.shared.tenant.TenantId;
import es.in2.issuanceportal.shared.tenant.TestTenants;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.entry;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The criteria of ac.md against the simulated source, configured exactly as the platform loads cgcom
 * ({@code local-env/postgres/portal-config/cgcom.json} of eudistack-platform-dev, copied as the fixture).
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
@ExtendWith(OutputCaptureExtension.class)
class EntitlementSimulatedIT {

    private static final String CONTEXT = "/issuance-portal";
    private static final String SANDBOX_HOST = "sandbox.127.0.0.1.nip.io";
    private static final TenantId SANDBOX = new TenantId("sandbox");
    /** Whatever personal data the checks handle: none of it may reach a log line. */
    private static final List<String> PERSONAL_DATA = List.of("00000001R", "00000002W", "00000003A", "280000001",
            "280000002", "289999999", "00000009D", "Lucía", "Prueba Activa", "Prueba Baja", "Colegio de Médicos",
            "Cardiology", "Family and Community Medicine", "SIM-0001-A", "Secretaría del Colegio");

    @Autowired
    private MockMvc mvc;
    @Autowired
    private AdminDatabase jdbc;
    private JourneySessions sessions;
    @Autowired
    private HolderRefs holderRefs;
    @MockitoSpyBean
    private AuthenticSourceAuditTrail trail;

    /**
     * The JSON is a copy of cgcom's local configuration in eudistack-platform-dev
     * ({@code local-env/postgres/portal-config/cgcom.json}), loaded for sandbox: change both together.
     */
    @BeforeEach
    void loadTheDoctorIdConfiguration() throws Exception {
        String config = new ClassPathResource("authenticsource/doctorid-portal-config.json")
                .getContentAsString(StandardCharsets.UTF_8);
        jdbc.sql("INSERT INTO \"sandbox_issuance_portal\".portal_config (tenant, config) VALUES ('sandbox', CAST(:config AS jsonb)) "
                        + "ON CONFLICT (tenant) DO UPDATE SET config = EXCLUDED.config")
                .param("config", config)
                .update();
    }

    /** The container is shared with the other integration tests, which expect no configuration. */
    @AfterEach
    void clearConfiguration() {
        jdbc.sql("DELETE FROM \"sandbox_issuance_portal\".portal_config").update();
    }

    @Test
    @DisplayName("AC-03, AC-04 — postEntitlement_activeByDni_confirmsAndKeepsTheDataEncrypted")
    void postEntitlement_activeByDni_confirmsAndKeepsTheDataEncrypted() throws Exception {
        TestHolder holder = journeyWith(IdentifierType.PERSONAL_ID, "00000001R");

        mvc.perform(entitlement(holder))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result").value("confirmed"))
                .andExpect(jsonPath("$.requests.length()").value(1))
                .andExpect(jsonPath("$.requests[0].id").value("r1"))
                .andExpect(jsonPath("$.requests[0].status").value("available"))
                .andExpect(jsonPath("$.requests[0].display_identifier").value("280000001"))
                .andExpect(jsonPath("$.requests[0].organization").value("Colegio de Médicos de Prueba"))
                .andExpect(jsonPath("$.requests[0].requested_at").value("2026-10-01T09:00:00Z"))
                .andExpect(jsonPath("$.requests[0].attestation.type_name").value("DoctorID"))
                .andExpect(jsonPath("$.requests[0].attestation.fields[0].value").value("Lucía Prueba Activa"))
                .andExpect(jsonPath("$.requests[0].attestation.fields[1].label").value("Número de colegiado"))
                .andExpect(jsonPath("$.requests[0].attestation.fields[1].value").value("280000001"))
                .andExpect(jsonPath("$.requests[0].attestation.fields[2].value").value("Colegio de Médicos de Prueba"))
                .andExpect(jsonPath("$.requests[0].attestation.fields[3].value")
                        .value("Family and Community Medicine, Cardiology"))
                .andExpect(jsonPath("$.requests[0].attestation.fields[4].value").value("Sí"))
                .andExpect(jsonPath("$..source_ref").isEmpty())
                .andExpect(jsonPath("$.requests[0].attestation.fields[?(@.value == '00000001R')]").isEmpty());

        UUID journeyId = sessions.journeyOf(SANDBOX, holder.ref()).orElseThrow();
        assertThat(journeyRow(journeyId)).containsEntry("step", "entitlement_confirmed");
        assertThat(sessions.read(SANDBOX, journeyOf(holder), Section.ENTITLEMENT)).isPresent();
        assertThat(jdbc.sql("SELECT position(convert_to('280000001', 'UTF8') in entitlement) "
                        + "FROM \"sandbox_issuance_portal\".journey_session WHERE journey_id = :id")
                .param("id", journeyId).query(Integer.class).single()).isZero();
    }

    @Test
    @DisplayName("AC-05 — postEntitlement_activeByRegistrationNumber_confirms")
    void postEntitlement_activeByRegistrationNumber_confirms() throws Exception {
        TestHolder holder = journeyWith(IdentifierType.COLEGIADO, "280000001");

        mvc.perform(entitlement(holder))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result").value("confirmed"));
    }

    @ParameterizedTest
    @CsvSource({"PERSONAL_ID,00000002W,no_requests", "PERSONAL_ID,00000009D,not_found", "COLEGIADO,289999999,not_found",
        "COLEGIADO,280000002,no_requests", "PERSONAL_ID,00000010X,not_found"})
    @DisplayName("AC-03 — postEntitlement_withoutRequestsOrUnknown_isNotConfirmedAndTheJourneyWithdrawn")
    void postEntitlement_withoutRequestsOrUnknown_isNotConfirmedAndTheJourneyWithdrawn(IdentifierType type, String value,
                                                                                       String reason) throws Exception {
        TestHolder holder = journeyWith(type, value);
        UUID journeyId = sessions.journeyOf(SANDBOX, holder.ref()).orElseThrow();

        mvc.perform(entitlement(holder))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result").value("not_confirmed"))
                .andExpect(jsonPath("$.reason").value(reason))
                .andExpect(jsonPath("$.requests").isEmpty());

        assertThat(journeyRow(journeyId))
                .containsEntry("state", "withdrawn")
                .containsEntry("withdrawal_reason", "not_entitled");
        assertThat(jdbc.sql("SELECT count(*) FROM \"sandbox_issuance_portal\".journey_session WHERE journey_id = :id")
                .param("id", journeyId).query(Integer.class).single()).isZero();
    }

    @Test
    @DisplayName("AC-01 — postEntitlement_threeRequests_confirmsWithTheThreeInTheOrderOfTheSource")
    void postEntitlement_threeRequests_confirmsWithTheThreeInTheOrderOfTheSource() throws Exception {
        TestHolder holder = journeyWith(IdentifierType.PERSONAL_ID, "00000005M");

        mvc.perform(entitlement(holder))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result").value("confirmed"))
                .andExpect(jsonPath("$.reason").doesNotExist())
                .andExpect(jsonPath("$.requests.length()").value(3))
                .andExpect(jsonPath("$.requests[0].id").value("r1"))
                .andExpect(jsonPath("$.requests[0].status").value("available"))
                .andExpect(jsonPath("$.requests[0].display_identifier").value("280000005-1"))
                .andExpect(jsonPath("$.requests[0].attestation.fields[3].value").value("Dermatology"))
                .andExpect(jsonPath("$.requests[1].id").value("r2"))
                .andExpect(jsonPath("$.requests[1].status").value("identity_mismatch"))
                .andExpect(jsonPath("$.requests[1].mismatched_fields[0]").value("given_name"))
                .andExpect(jsonPath("$.requests[1].attestation").doesNotExist())
                .andExpect(jsonPath("$.requests[2].id").value("r3"))
                .andExpect(jsonPath("$.requests[2].status").value("available"))
                .andExpect(jsonPath("$.requests[2].organization").value("Colegio de Médicos de Prueba (Sección Sur)"))
                .andExpect(jsonPath("$.requests[2].attestation.fields[3].value").value("Psychiatry"))
                .andExpect(jsonPath("$..source_ref").isEmpty());

        assertThat(journeyRow(journeyOf(holder))).containsEntry("step", "entitlement_confirmed");
    }

    @Test
    @DisplayName("EC-08 — postEntitlement_oneAvailableAndOneMismatch_isConfirmedWithBoth")
    void postEntitlement_oneAvailableAndOneMismatch_isConfirmedWithBoth() throws Exception {
        TestHolder holder = journeyWith(IdentifierType.COLEGIADO, "280000004");

        mvc.perform(entitlement(holder))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result").value("confirmed"))
                .andExpect(jsonPath("$.requests[0].status").value("available"))
                .andExpect(jsonPath("$.requests[1].status").value("identity_mismatch"))
                .andExpect(jsonPath("$.requests[1].mismatched_fields[0]").value("family_names"));
    }

    @ParameterizedTest
    @CsvSource({"00000006Y,identity_mismatch", "00000007F,identifier_mismatch"})
    @DisplayName("AC-04 — postEntitlement_onlyRequestDoesNotMatch_isNotConfirmedWithoutReasonAndWithdraws")
    void postEntitlement_onlyRequestDoesNotMatch_isNotConfirmedWithoutReasonAndWithdraws(String dni, String status)
            throws Exception {
        TestHolder holder = journeyWith(IdentifierType.PERSONAL_ID, dni);
        UUID journeyId = journeyOf(holder);

        mvc.perform(entitlement(holder))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result").value("not_confirmed"))
                .andExpect(jsonPath("$.reason").doesNotExist())
                .andExpect(jsonPath("$.requests.length()").value(1))
                .andExpect(jsonPath("$.requests[0].id").value("r1"))
                .andExpect(jsonPath("$.requests[0].status").value(status))
                .andExpect(jsonPath("$.requests[0].attestation").doesNotExist());

        assertThat(journeyRow(journeyId)).containsEntry("state", "withdrawn")
                .containsEntry("withdrawal_reason", "not_entitled");
    }

    @Test
    @DisplayName("AC-04 — postEntitlement_identityMismatch_saysWhichDataDoesNotMatch")
    void postEntitlement_identityMismatch_saysWhichDataDoesNotMatch() throws Exception {
        mvc.perform(entitlement(journeyWith(IdentifierType.PERSONAL_ID, "00000006Y")))
                .andExpect(jsonPath("$.requests[0].mismatched_fields.length()").value(2))
                .andExpect(jsonPath("$.requests[0].mismatched_fields[0]").value("given_name"))
                .andExpect(jsonPath("$.requests[0].mismatched_fields[1]").value("family_names"));
    }

    @Test
    @DisplayName("EC-05 — postEntitlement_renewal_isShownAsRenewal")
    void postEntitlement_renewal_isShownAsRenewal() throws Exception {
        mvc.perform(entitlement(journeyWith(IdentifierType.PERSONAL_ID, "00000008P")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result").value("confirmed"))
                .andExpect(jsonPath("$.requests[0].status").value("available"))
                .andExpect(jsonPath("$.requests[0].renewal").value(true));
    }

    @Test
    @DisplayName("EC-04 — postEntitlement_valuesInTheFormOfAList_areShownJoined")
    void postEntitlement_valuesInTheFormOfAList_areShownJoined() throws Exception {
        TestHolder holder = journeyWith(IdentifierType.PERSONAL_ID, "00000011B");

        mvc.perform(entitlement(holder))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.requests[0].attestation.fields[2].value")
                        .value("Colegio de Médicos de Prueba, Colegio de Médicos de Prueba (Sección Norte)"))
                .andExpect(jsonPath("$.requests[0].attestation.fields[3].label").value("Especialidad"))
                .andExpect(jsonPath("$.requests[0].attestation.fields[3].value").value("Cardiología, Medicina interna"));
    }

    @Test
    @DisplayName("AC-09, NFR-2 — postEntitlement_slowRecord_isUnavailableWithinTheTimeout")
    void postEntitlement_slowRecord_isUnavailableWithinTheTimeout(CapturedOutput output) throws Exception {
        int before = output.getOut().length();
        TestHolder holder = journeyWith(IdentifierType.PERSONAL_ID, "00000003A");
        UUID journeyId = sessions.journeyOf(SANDBOX, holder.ref()).orElseThrow();

        long start = System.nanoTime();
        mvc.perform(entitlement(holder))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().string(HttpHeaders.RETRY_AFTER, "30"))
                .andExpect(jsonPath("$.type").value("authentic_source_unavailable"));
        Duration took = Duration.ofNanos(System.nanoTime() - start);

        assertThat(took).isBetween(Duration.ofSeconds(10), Duration.ofSeconds(11));
        assertThat(journeyRow(journeyId)).containsEntry("state", "in_progress").containsEntry("step", "identified");
        assertThat(sessions.read(SANDBOX, journeyOf(holder), Section.ENTITLEMENT)).isEmpty();
        List<Event> traces = RecordedAudit.events(trail, Event.class);
        assertThat(traces).singleElement().satisfies(trace ->
                assertThat(trace.result()).isEqualTo(Result.UNAVAILABLE));
        assertThat(output.getOut().substring(before) + traces)
                .doesNotContain(PERSONAL_DATA.toArray(String[]::new))
                .doesNotContain("Prueba Lenta", "Geriatrics");
    }

    @Test
    @DisplayName("AC-11, NFR-5, NFR-6 — postEntitlement_everyCheck_tracedWithoutPersonalData")
    void postEntitlement_everyCheck_tracedWithoutPersonalData(CapturedOutput output) throws Exception {
        int before = output.getOut().length();

        mvc.perform(entitlement(journeyWith(IdentifierType.PERSONAL_ID, "00000001R"))).andExpect(status().isOk());
        mvc.perform(entitlement(journeyWith(IdentifierType.COLEGIADO, "280000002"))).andExpect(status().isOk());
        mvc.perform(entitlement(journeyWith(IdentifierType.PERSONAL_ID, "00000009D"))).andExpect(status().isOk());

        List<Event> traces = RecordedAudit.events(trail, Event.class);
        assertThat(traces).extracting(Event::result)
                .containsExactly(Result.CONFIRMED, Result.NOT_CONFIRMED, Result.NOT_CONFIRMED);
        assertThat(traces.get(0)).satisfies(trace -> {
            assertThat(trace.identifierType().code()).isEqualTo("personal_id");
            assertThat(trace.adapter()).isEqualTo("simulated");
            assertThat(trace.attestationType()).isEqualTo("doctorid.sd.1");
            assertThat(trace.duration()).isNotNull();
            assertThat(trace.requestsByStatus()).containsExactly(entry(RequestStatus.AVAILABLE, 1));
        });
        assertThat(traces.get(1)).satisfies(trace -> {
            assertThat(trace.reason()).contains(NotConfirmedReason.NO_REQUESTS);
            assertThat(trace.identifierType().code()).isEqualTo("colegiado");
            assertThat(trace.requestsByStatus()).isEmpty();
        });
        assertThat(traces.get(2).reason()).contains(NotConfirmedReason.NOT_FOUND);
        assertThat(output.getOut().substring(before) + traces).doesNotContain(PERSONAL_DATA.toArray(String[]::new));
    }

    @Test
    @DisplayName("NFR-1 — postEntitlement_activeHolder_p95UnderThreeHundredMilliseconds")
    void postEntitlement_activeHolder_p95UnderThreeHundredMilliseconds() throws Exception {
        TestHolder holder = journeyWith(IdentifierType.PERSONAL_ID, "00000001R");
        for (int i = 0; i < 20; i++) {
            mvc.perform(entitlement(holder)).andExpect(status().isOk());
        }

        List<Long> micros = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            long start = System.nanoTime();
            mvc.perform(entitlement(holder)).andExpect(status().isOk());
            micros.add((System.nanoTime() - start) / 1_000);
        }

        micros.sort(Comparator.naturalOrder());
        long p95 = micros.get((int) Math.ceil(micros.size() * 0.95) - 1);
        System.out.printf("NFR-1 entitlement check p95=%.1f ms p50=%.1f ms max=%.1f ms over %d calls%n",
                p95 / 1000.0, micros.get(micros.size() / 2) / 1000.0, micros.getLast() / 1000.0, micros.size());
        assertThat(Duration.ofNanos(p95 * 1_000)).isLessThan(Duration.ofMillis(300));
    }

    /** A journey whose identity is what the Journey module writes from the holder's Access Token. */
    private TestHolder journeyWith(IdentifierType type, String value) throws Exception {
        TestHolder holder = TestHolder.of(SANDBOX, holderRefs);
        mvc.perform(MockMvcRequestBuilders.post(CONTEXT + "/api/v1/journey")
                        .contextPath(CONTEXT)
                        .with(host())
                        .with(holder.token()))
                .andExpect(status().isCreated());
        sessions.write(SANDBOX, journeyOf(holder), Section.IDENTITY,
                new HolderIdentity("Lucía", "Prueba Activa", new PersonalIdentifier(type, value), null).toJson());
        return holder;
    }

    private UUID journeyOf(TestHolder holder) {
        return sessions.journeyOf(SANDBOX, holder.ref()).orElseThrow();
    }

    private Map<String, Object> journeyRow(UUID id) {
        return jdbc.sql("SELECT state, step, withdrawal_reason FROM \"sandbox_issuance_portal\".journey WHERE id = :id")
                .param("id", id).query().singleRow();
    }

    private static MockHttpServletRequestBuilder entitlement(TestHolder holder) {
        return MockMvcRequestBuilders.post(CONTEXT + "/api/v1/entitlement")
                .contextPath(CONTEXT)
                .with(holder.token())
                .with(host());
    }

    private static RequestPostProcessor host() {
        return request -> {
            request.setServerName(SANDBOX_HOST);
            return request;
        };
    }

    /** Called as a request of the tenant calls it: inside that tenant's context (EUD-381). */
    @Autowired
    void tenantScopedSessions(JourneySessions sessions) {
        this.sessions = TestTenants.scoped(JourneySessions.class, sessions);
    }
}
