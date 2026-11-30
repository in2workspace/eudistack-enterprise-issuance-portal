package es.in2.issuanceportal.journey.infrastructure.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.http.Fault;
import com.github.tomakehurst.wiremock.stubbing.Scenario;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import es.in2.issuanceportal.RecordedAudit;
import es.in2.issuanceportal.journey.application.port.JourneyAuditTrail;
import es.in2.issuanceportal.journey.application.port.JourneyAuditTrail.IssuanceOutcome;
import es.in2.issuanceportal.journey.application.port.JourneyAuditTrail.IssuanceRequested;
import es.in2.issuanceportal.journey.application.port.JourneyAuditTrail.OnboardingTicketRequested;
import es.in2.issuanceportal.journey.application.port.JourneyAuditTrail.TicketOutcome;
import es.in2.issuanceportal.session.api.IssuanceRecord;
import es.in2.issuanceportal.session.api.Section;
import es.in2.issuanceportal.shared.security.TestHolder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@code POST /journey/confirmation} of EUD-277 phase 1 through the service's real HTTP clients: the Verifier
 * that gives the system token, the Issuer and the tenant's Wallet Unit Service, over WireMock, with PostgreSQL.
 * The adapters have their own tests; this checks what the holder, the three systems and the audit trail see
 * together.
 */
class ConfirmationSystemsIT extends SystemIssuanceITSupport {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern CLIENT_ASSERTION = Pattern.compile("client_assertion=([^&]+)");

    @MockitoSpyBean
    private JourneyAuditTrail trail;

    @Test
    @DisplayName("EUD-277 AC-03 — the Verifier, then the Issuer, then the Wallet Unit Service, and the journey completes")
    void confirm_entitledHolder_completesWithTheOfferAndTheOnboardingAddress() throws Exception {
        configure(true);
        everythingWorks();
        TestHolder holder = entitledJourney();

        MvcResult result = mvc.perform(confirmation(holder))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.credential_offer_uri").value(OFFER))
                .andExpect(jsonPath("$.expires_at").isNotEmpty())
                .andExpect(jsonPath("$.onboarding_url").value(ONBOARDING_URL))
                .andExpect(jsonPath("$.onboarding_expires_at").isNotEmpty())
                .andReturn();

        UUID key = keyOf(holder);
        assertThat(result.getResponse().getContentAsString()).doesNotContain(key.toString());
        List<LoggedRequest> tokenRequests = requestsTo(TOKEN_PATH);
        assertThat(tokenRequests).hasSize(1);
        assertThat(tokenRequests.getFirst().getBodyAsString())
                .contains("grant_type=client_credentials", "client_assertion=");
        List<LoggedRequest> issuances = requestsTo(ISSUANCES_PATH);
        assertThat(issuances).hasSize(1);
        LoggedRequest issuance = issuances.getFirst();
        assertThat(issuance.getHeader("Authorization")).isEqualTo("Bearer " + ACCESS_TOKEN);
        assertThat(issuance.getHeader("X-Idempotency-Key")).isEqualTo(key.toString());
        JsonNode body = JSON.readTree(issuance.getBodyAsString());
        assertIssuanceBody(body);
        List<LoggedRequest> tickets = requestsTo(TICKETS_PATH);
        assertThat(tickets).hasSize(1);
        assertThat(tickets.getFirst().getHeader("Authorization")).isEqualTo("Bearer " + ACCESS_TOKEN);
        JsonNode ticket = JSON.readTree(tickets.getFirst().getBodyAsString());
        assertThat(ticket.get("email").asText()).isEqualTo(EMAIL);
        assertThat(ticket.get("credentialOffer").asText()).isEqualTo(OFFER);
        assertThat(ticket.get("expiresIn").asLong()).isBetween(530L, 540L);
        Map<String, Object> row = rowOf(holder);
        assertThat(row).containsEntry("state", "completed")
                .containsEntry("step", "offer_obtained")
                .containsEntry("issuance_process_id", key);
        assertHolderTokenNeverSent();
    }

    @Test
    @DisplayName("EUD-277 AC-10 — a tenant without ticket never asks the Wallet Unit Service and answers only the offer")
    void confirm_tenantWithoutOnboarding_answersTheOfferWithoutCallingTheWalletUnitService() throws Exception {
        everythingWorks();
        TestHolder holder = entitledJourney();

        mvc.perform(confirmation(holder))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.credential_offer_uri").value(OFFER))
                .andExpect(jsonPath("$.expires_at").isNotEmpty())
                .andExpect(jsonPath("$.onboarding_url").doesNotExist())
                .andExpect(jsonPath("$.onboarding_expires_at").doesNotExist());

        assertThat(requestsTo(TICKETS_PATH)).isEmpty();
        assertThat(rowOf(holder)).containsEntry("state", "completed");
        assertHolderTokenNeverSent();
    }

    @Test
    @DisplayName("EUD-359 ES-07 — the ticket fails for the second request: its process is kept, the journey stays completed and the retry renews its offer")
    void confirm_ticketFailsForTheSecondRequest_keepsItsProcessAndTheRetryRenewsItsOffer() throws Exception {
        configure(true);
        everythingWorks();
        TestHolder holder = entitledJourney();
        es.in2.issuanceportal.session.api.EntitlementRecord known = es.in2.issuanceportal.session.api.EntitlementRecord
                .fromJson(sessions.read(SANDBOX, journeyOf(holder), Section.ENTITLEMENT).orElseThrow());
        es.in2.issuanceportal.session.api.EntitlementRecord.Request first = known.requests().getFirst();
        sessions.write(SANDBOX, journeyOf(holder), Section.ENTITLEMENT, new es.in2.issuanceportal.session.api
                .EntitlementRecord(known.identifierType(), known.email(), List.of(first,
                new es.in2.issuanceportal.session.api.EntitlementRecord.Request("r2", "SIM-2", first.status(),
                        first.mismatchedFields(), false, null, null, null, null, first.claims(), first.preview())),
                known.checkedAt()).toJson());
        mvc.perform(confirmation(holder, "r1")).andExpect(status().isOk());
        WIRE.stubFor(post(urlEqualTo(TICKETS_PATH)).willReturn(aResponse().withStatus(500)));

        mvc.perform(confirmation(holder, "r2"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.type").value("onboarding_unavailable"));

        assertThat(rowOf(holder)).containsEntry("state", "completed");
        assertThat(jdbc.sql("SELECT count(*) FROM \"sandbox_issuance_portal\".journey_issuance WHERE journey_id = :id")
                .param("id", journeyOf(holder)).query(Long.class).single()).isEqualTo(2L);
        List<LoggedRequest> issuances = requestsTo(ISSUANCES_PATH);
        assertThat(issuances).hasSize(2);
        assertThat(issuances.get(0).getHeader("X-Idempotency-Key"))
                .isNotEqualTo(issuances.get(1).getHeader("X-Idempotency-Key"));
        UUID processOfSecond = jdbc.sql("SELECT issuance_process_id FROM \"sandbox_issuance_portal\".journey_issuance "
                + "WHERE journey_id = :id AND request_id = 'r2'").param("id", journeyOf(holder)).query(UUID.class).single();
        walletUnitServiceCreatesTicket();

        mvc.perform(confirmation(holder, "r2")).andExpect(status().isOk());

        assertThat(requestsTo(ISSUANCES_PATH)).hasSize(2);
        assertThat(requestsTo(ISSUANCES_PATH + "/" + processOfSecond + "/credential-offer")).hasSize(1);
        assertHolderTokenNeverSent();
        assertThat(logs.text()).doesNotContain(personalAndSecret());
    }

    @Test
    @DisplayName("EUD-277 AC-01 — without a confirmed entitlement no system is asked and the journey does not change")
    void confirm_noEntitlement_isStepNotAllowedAndNoSystemIsAsked() throws Exception {
        configure(true);
        everythingWorks();
        TestHolder holder = identifiedJourney();
        Map<String, Object> before = rowOf(holder);

        mvc.perform(confirmation(holder))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.type").value("step_not_allowed"));

        assertThat(requestsToAnySystem()).isZero();
        assertThat(rowOf(holder)).isEqualTo(before);
        assertThat(sessions.read(SANDBOX, journeyOf(holder), Section.ISSUANCE)).isEmpty();
    }

    @Test
    @DisplayName("EUD-277 AC-05 — a tenant without machine credential gets no token and no issuance: 503 issuance_unavailable")
    void confirm_noMachineCredential_isIssuanceUnavailableAndNothingIsAsked() throws Exception {
        configure(true);
        everythingWorks();
        Files.deleteIfExists(SECRETS.resolve("sandbox.json"));
        TestHolder holder = entitledJourney();

        mvc.perform(confirmation(holder))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.type").value("issuance_unavailable"));

        assertThat(requestsToAnySystem()).isZero();
        assertStillInProgressWithEntitlement(holder);
    }

    @Test
    @DisplayName("EUD-277 ES-05 — a Verifier that rejects the client assertion gives 503 issuance_unavailable and no issuance")
    void confirm_verifierRejectsTheAssertion_isIssuanceUnavailableAndTheIssuerIsNotAsked() throws Exception {
        configure(true);
        issuerIssues();
        walletUnitServiceCreatesTicket();
        WIRE.stubFor(post(urlEqualTo(TOKEN_PATH)).willReturn(aResponse().withStatus(401)
                .withHeader("Content-Type", "application/json").withBody("{\"error\":\"invalid_client\"}")));
        TestHolder holder = entitledJourney();

        mvc.perform(confirmation(holder))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.type").value("issuance_unavailable"));

        assertThat(requestsTo(TOKEN_PATH)).hasSize(1);
        assertThat(requestsTo(ISSUANCES_PATH)).isEmpty();
        assertThat(requestsTo(TICKETS_PATH)).isEmpty();
        assertStillInProgressWithEntitlement(holder);
    }

    @Test
    @DisplayName("EUD-277 EC-05 — the tenant's token is reused: two journeys, one request to the Verifier")
    void confirm_twoJourneysOfTheTenant_askTheVerifierOnce() throws Exception {
        everythingWorks();

        mvc.perform(confirmation(entitledJourney())).andExpect(status().isOk());
        mvc.perform(confirmation(entitledJourney())).andExpect(status().isOk());

        assertThat(requestsTo(TOKEN_PATH)).hasSize(1);
        assertThat(requestsTo(ISSUANCES_PATH)).hasSize(2);
    }

    @Test
    @DisplayName("EUD-277 AC-06 — after a network error the retry has the same key and the journey keeps one process")
    void confirm_networkErrorThenSuccess_retriesWithTheSameKeyAndKeepsOneProcess() throws Exception {
        verifierGrants();
        WIRE.stubFor(post(urlEqualTo(ISSUANCES_PATH)).inScenario("issuance").whenScenarioStateIs(Scenario.STARTED)
                .willSetStateTo("recovered").willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));
        WIRE.stubFor(post(urlEqualTo(ISSUANCES_PATH)).inScenario("issuance").whenScenarioStateIs("recovered")
                .willReturn(issued()));
        TestHolder holder = entitledJourney();

        mvc.perform(confirmation(holder)).andExpect(status().isOk());

        List<LoggedRequest> attempts = requestsTo(ISSUANCES_PATH);
        assertThat(attempts).hasSize(2);
        assertThat(attempts).extracting(attempt -> attempt.getHeader("X-Idempotency-Key"))
                .containsOnly(keyOf(holder).toString());
        assertThat(processOf(holder)).isEqualTo(keyOf(holder));
        assertThat(processesOfJourney(holder)).isEqualTo(1);
    }

    @Test
    @DisplayName("EUD-277 AC-06 — a 4xx from the Issuer is not retried: 502 issuance_rejected")
    void confirm_issuerAnswers4xx_isIssuanceRejectedAndNotRetried() throws Exception {
        configure(true);
        verifierGrants();
        walletUnitServiceCreatesTicket();
        WIRE.stubFor(post(urlEqualTo(ISSUANCES_PATH)).willReturn(aResponse().withStatus(400)
                .withHeader("Content-Type", "application/problem+json").withBody("{\"type\":\"error\"}")));
        TestHolder holder = entitledJourney();

        mvc.perform(confirmation(holder))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.type").value("issuance_rejected"));

        assertThat(requestsTo(ISSUANCES_PATH)).hasSize(1);
        assertThat(requestsTo(TICKETS_PATH)).isEmpty();
        assertStillInProgressWithEntitlement(holder);
    }

    @Test
    @DisplayName("EUD-277 ES-03 — a success without Location is 502 issuance_rejected and no ticket is asked")
    void confirm_issuerAnswersWithoutLocation_isIssuanceRejected() throws Exception {
        configure(true);
        verifierGrants();
        walletUnitServiceCreatesTicket();
        WIRE.stubFor(post(urlEqualTo(ISSUANCES_PATH)).willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "application/json")
                .withBody("{\"responses\":[{\"channel\":\"ui\",\"status\":200,\"body\":{\"credential_offer_uri\":\""
                        + OFFER + "\"}}]}")));
        TestHolder holder = entitledJourney();

        mvc.perform(confirmation(holder))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.type").value("issuance_rejected"));

        assertThat(requestsTo(TICKETS_PATH)).isEmpty();
        assertStillInProgressWithEntitlement(holder);
        assertThat(logs.text()).doesNotContain(EMAIL, OFFER);
    }

    @Test
    @DisplayName("EUD-277 EC-02 — after issuance_unavailable the next confirmation reuses the key and ends with one process")
    void confirm_afterIssuanceUnavailable_reusesTheKeyAndEndsWithOneProcess() throws Exception {
        verifierGrants();
        WIRE.stubFor(post(urlEqualTo(ISSUANCES_PATH)).willReturn(aResponse().withStatus(500)));
        TestHolder holder = entitledJourney();
        mvc.perform(confirmation(holder))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.type").value("issuance_unavailable"));
        UUID keptKey = keyOf(holder);
        issuerIssues();

        mvc.perform(confirmation(holder)).andExpect(status().isOk());

        assertThat(requestsTo(ISSUANCES_PATH)).extracting(request -> request.getHeader("X-Idempotency-Key"))
                .containsExactly(keptKey.toString(), keptKey.toString());
        assertThat(processOf(holder)).isEqualTo(keptKey);
        assertThat(processesOfJourney(holder)).isEqualTo(1);
    }

    @Test
    @DisplayName("EUD-277 NFR-2 — a confirmation repeated after completing, or after the ticket failed, adds no process")
    void confirm_repeated_neverAsksTheIssuerForAnotherProcess() throws Exception {
        everythingWorks();
        TestHolder completed = entitledJourney();
        mvc.perform(confirmation(completed)).andExpect(status().isOk());
        // Completed and active (AD-18), not closed: its address still works, so nothing is asked again.
        mvc.perform(confirmation(completed)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.type").value("step_not_allowed"));
        assertThat(requestsTo(ISSUANCES_PATH)).hasSize(1);

        WIRE.resetRequests();
        configure(true);
        WIRE.stubFor(post(urlEqualTo(TICKETS_PATH)).willReturn(aResponse().withStatus(500)));
        TestHolder withoutTicket = entitledJourney();
        mvc.perform(confirmation(withoutTicket)).andExpect(status().isServiceUnavailable());
        UUID process = processOf(withoutTicket);
        assertThat(process).isNotNull();
        walletUnitServiceCreatesTicket();

        // The process exists: the retry asks the Issuer for a new offer of it, never for another process.
        mvc.perform(confirmation(withoutTicket)).andExpect(status().isOk());

        assertThat(requestsTo(ISSUANCES_PATH)).hasSize(1);
        assertThat(requestsTo(ISSUANCES_PATH + "/" + process + "/credential-offer")).hasSize(1);
        assertThat(requestsTo(TICKETS_PATH)).hasSize(2);
        assertThat(processOf(withoutTicket)).isEqualTo(process);
    }

    @Test
    @DisplayName("EUD-277 NFR-2 — two confirmations at once give one key to the Issuer and one process to the journey")
    void confirm_twoAtOnce_shareOneKeyAndEndWithOneProcess() throws Exception {
        verifierGrants();
        WIRE.stubFor(post(urlEqualTo(ISSUANCES_PATH)).willReturn(issued().withFixedDelay(300)));
        TestHolder holder = entitledJourney();
        CyclicBarrier together = new CyclicBarrier(2);

        List<MvcResult> results = new ArrayList<>();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<MvcResult>> calls = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                calls.add(pool.submit(() -> {
                    together.await(10, TimeUnit.SECONDS);
                    return mvc.perform(confirmation(holder)).andReturn();
                }));
            }
            for (Future<MvcResult> call : calls) {
                results.add(call.get(30, TimeUnit.SECONDS));
            }
        }

        assertThat(results).allSatisfy(result -> assertThat(result.getResponse().getStatus()).isEqualTo(200));
        assertThat(results.get(0).getResponse().getContentAsString())
                .isEqualTo(results.get(1).getResponse().getContentAsString());
        Set<String> keys = requestsTo(ISSUANCES_PATH).stream()
                .map(request -> request.getHeader("X-Idempotency-Key")).collect(Collectors.toSet());
        assertThat(keys).containsExactly(keyOf(holder).toString());
        assertThat(processOf(holder)).isEqualTo(keyOf(holder));
        assertThat(processesOfJourney(holder)).isEqualTo(1);
    }

    @ParameterizedTest(name = "the Wallet Unit Service answers {0}")
    @ValueSource(ints = {400, 401, 500})
    @DisplayName("EUD-277 AC-12 — a Wallet Unit Service that rejects or fails: 503 onboarding_unavailable, process kept, no offer")
    void confirm_walletUnitServiceFails_isOnboardingUnavailableAndKeepsOnlyTheProcess(int status) throws Exception {
        configure(true);
        verifierGrants();
        issuerIssues();
        WIRE.stubFor(post(urlEqualTo(TICKETS_PATH)).willReturn(aResponse().withStatus(status)));
        TestHolder holder = entitledJourney();

        MvcResult result = mvc.perform(confirmation(holder))
                .andExpect(status().isServiceUnavailable())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.type").value("onboarding_unavailable"))
                .andExpect(jsonPath("$.credential_offer_uri").doesNotExist())
                .andExpect(jsonPath("$.onboarding_url").doesNotExist())
                .andReturn();

        assertThat(result.getResponse().getContentAsString()).doesNotContain("openid-credential-offer");
        Map<String, Object> row = rowOf(holder);
        assertThat(row).containsEntry("state", "in_progress")
                .containsEntry("step", "email_verified")
                .containsEntry("issuance_process_id", keyOf(holder));
        IssuanceRecord.Entry stored = IssuanceRecord.fromJson(sessions.read(SANDBOX, journeyOf(holder), Section.ISSUANCE).orElseThrow()).entry("r1").orElseThrow();
        assertThat(stored.offerUri()).isEmpty();
        assertThat(stored.onboarding()).isEmpty();
        assertThat(requestsTo(TICKETS_PATH)).hasSize(1);
        assertThat(RecordedAudit.events(trail, IssuanceRequested.class)).extracting(IssuanceRequested::result)
                .containsExactly(IssuanceOutcome.ONBOARDING_FAILED);
    }

    /** How a confirmation ends, for the audit trail of AC-15. */
    enum Outcome {
        ISSUED("issued", true, true),
        ISSUER_REJECTS("rejected", false, false),
        ISSUER_UNAVAILABLE("unavailable", false, false),
        NO_SYSTEM_TOKEN("system_token_unavailable", false, false),
        TICKET_FAILS("onboarding_failed", true, true);

        final String result;
        final boolean hasProcess;
        final boolean asksTicket;

        Outcome(String result, boolean hasProcess, boolean asksTicket) {
            this.result = result;
            this.hasProcess = hasProcess;
            this.asksTicket = asksTicket;
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Outcome.class)
    @DisplayName("EUD-277 AC-15 — one event per issuance request and per ticket, and nothing personal or secret in any line")
    void confirm_anyOutcome_leavesOneEventPerRequestAndNoPersonalDataOrSecretInTheLogs(Outcome outcome) throws Exception {
        configure(true);
        everythingWorks();
        switch (outcome) {
            case ISSUER_REJECTS -> WIRE.stubFor(post(urlEqualTo(ISSUANCES_PATH)).willReturn(aResponse().withStatus(400)
                    .withBody("{\"detail\":\"" + EMAIL + " " + OFFER + "\"}")));
            case ISSUER_UNAVAILABLE -> WIRE.stubFor(post(urlEqualTo(ISSUANCES_PATH)).willReturn(aResponse().withStatus(500)
                    .withBody("{\"detail\":\"" + EMAIL + " " + OFFER + "\"}")));
            case NO_SYSTEM_TOKEN -> WIRE.stubFor(post(urlEqualTo(TOKEN_PATH)).willReturn(aResponse().withStatus(401)
                    .withBody("{\"error\":\"invalid_client\"}")));
            case TICKET_FAILS -> WIRE.stubFor(post(urlEqualTo(TICKETS_PATH)).willReturn(aResponse().withStatus(500)
                    .withBody("{\"detail\":\"" + EMAIL + " " + OFFER + "\"}")));
            default -> {
                // everything works: already stubbed by everythingWorks()
            }
        }
        TestHolder holder = entitledJourney();

        mvc.perform(confirmation(holder));

        List<IssuanceRequested> issuance = RecordedAudit.events(trail, IssuanceRequested.class);
        assertThat(issuance).extracting(request -> request.result().code()).containsExactly(outcome.result);
        Optional<UUID> process = issuance.getFirst().issuanceProcessId();
        assertThat(process.isPresent()).isEqualTo(outcome.hasProcess);
        if (outcome.hasProcess) {
            assertThat(process).contains(processOf(holder));
        }
        List<OnboardingTicketRequested> ticket = RecordedAudit.events(trail, OnboardingTicketRequested.class);
        if (outcome.asksTicket) {
            assertThat(ticket).extracting(OnboardingTicketRequested::result)
                    .containsExactly(outcome == Outcome.ISSUED ? TicketOutcome.CREATED : TicketOutcome.FAILED);
        } else {
            assertThat(ticket).isEmpty();
        }
        assertThat(logs.text() + RecordedAudit.events(trail, Record.class)).doesNotContain(personalAndSecret());
        assertHolderTokenNeverSent();
    }

    // --- helpers ---

    private UUID keyOf(TestHolder holder) {
        return IssuanceRecord.fromJson(sessions.read(SANDBOX, journeyOf(holder), Section.ISSUANCE).orElseThrow()).entry("r1").orElseThrow().idempotencyKey();
    }

    private long processesOfJourney(TestHolder holder) {
        return jdbc.sql("SELECT count(*) FROM \"sandbox_issuance_portal\".journey_issuance WHERE journey_id = :id")
                .param("id", journeyOf(holder)).query(Long.class).single();
    }

    private static void assertIssuanceBody(JsonNode body) {
        assertThat(body.get("credential_configuration_id").asText()).isEqualTo("doctorid.sd.1");
        assertThat(body.get("email").asText()).isEqualTo(EMAIL);
        assertThat(body.get("delivery").asText()).isEqualTo("ui");
        assertThat(body.get("grant_type").asText()).isEqualTo("authorization_code");
        JsonNode payload = body.get("payload");
        assertThat(payload.get("givenName").asText()).isEqualTo(GIVEN_NAME);
        assertThat(payload.get("familyName").asText()).isEqualTo(FAMILY_NAME);
        assertThat(payload.get("personal_administrative_number").asText()).isEqualTo(ADMINISTRATIVE_NUMBER);
        assertThat(payload.get("medical_board").toString()).contains(MEDICAL_BOARD);
        assertThat(payload.get("medical_speciality").toString()).contains(SPECIALITY);
        assertThat(payload.get("legally_entitled").asBoolean()).isTrue();
        assertThat(payload.fieldNames()).toIterable().containsExactlyInAnyOrder("givenName", "familyName",
                "personal_administrative_number", "medical_board", "medical_speciality", "legally_entitled");
    }

    private void assertStillInProgressWithEntitlement(TestHolder holder) {
        Map<String, Object> row = rowOf(holder);
        assertThat(row).containsEntry("state", "in_progress")
                .containsEntry("step", "email_verified");
        assertThat(row.get("issuance_process_id")).isNull();
        assertThat(sessions.read(SANDBOX, journeyOf(holder), Section.ENTITLEMENT)).isPresent();
    }

    /** What AC-15 keeps out of every line: the holder's data, the offer and address, and the tenant's secrets. */
    private String[] personalAndSecret() {
        List<String> values = new ArrayList<>(List.of(EMAIL, TOKEN_EMAIL, GIVEN_NAME, FAMILY_NAME, DNI,
                ADMINISTRATIVE_NUMBER, MEDICAL_BOARD, SPECIALITY, OFFER, "credential_offer_uri", ONBOARDING_URL,
                "ticket-fixed", ACCESS_TOKEN, MACHINE.credentialJwt(),
                MACHINE.key().getD().toString()));
        values.addAll(HOLDER_TOKENS);
        for (LoggedRequest request : WIRE.findAll(postRequestedFor(urlEqualTo(TOKEN_PATH)))) {
            Matcher found = CLIENT_ASSERTION.matcher(request.getBodyAsString());
            if (found.find()) {
                values.add(found.group(1));
            }
        }
        return values.toArray(String[]::new);
    }
}
