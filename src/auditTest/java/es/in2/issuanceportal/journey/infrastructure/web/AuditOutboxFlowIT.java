package es.in2.issuanceportal.journey.infrastructure.web;

import ch.qos.logback.classic.Level;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import es.in2.issuanceportal.TestcontainersConfiguration;
import es.in2.issuanceportal.journey.RecordingEmailCodeMailer;
import es.in2.issuanceportal.session.api.HolderIdentity;
import es.in2.issuanceportal.session.api.IssuanceRecord;
import es.in2.issuanceportal.session.api.MalformedRequestIds;
import es.in2.issuanceportal.session.api.Section;
import es.in2.issuanceportal.shared.audit.IssuancePortalCatalogue;
import es.in2.issuanceportal.shared.security.TestHolder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Every operation of the service with the audit publisher on and the dispatcher off, over HTTP and PostgreSQL: what
 * each one leaves in the outbox, and what a failing outbox undoes.
 */
@SpringBootTest(properties = "auditoria.publisher.enabled=true")
@AutoConfigureMockMvc
@Import({TestcontainersConfiguration.class, JourneyFlowITSupport.Mail.class})
@DirtiesContext
class AuditOutboxFlowIT extends JourneyFlowITSupport {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** A row of the outbox. */
    private record Staged(String type, String tenant, String status, String correlationId, JsonNode payload) {

        String result() {
            return payload.get("result").asText();
        }

        String reason() {
            return payload.path("reason").asText(null);
        }

        String actorKind() {
            return payload.get("actor").get("kind").asText();
        }

        String actorId() {
            return payload.get("actor").get("id").asText();
        }
    }

    @BeforeEach
    void setUpOutbox() {
        everythingWorks();
        configure(IDENTITY_ONLY_CONFIG);
        jdbc.sql("DELETE FROM public.audit_outbox").update();
    }

    @AfterEach
    void restoreOutbox() {
        jdbc.sql("DROP TRIGGER IF EXISTS reject_event ON public.audit_outbox").update();
        jdbc.sql("DROP TRIGGER IF EXISTS reject_at_commit ON public.audit_outbox").update();
    }

    @Nested
    @DisplayName("AC-01, AC-03, AC-04, AC-05 — a whole journey")
    class WholeJourney {

        @Test
        void journey_fromOpeningToEnd_leavesOnePendingEventPerFact() throws Exception {
            // Arrange
            TestHolder holder = TestHolder.of(SANDBOX, holderRefs);

            // Act
            UUID journey = completeAndEnd(holder);

            // Assert
            List<Staged> events = outbox();
            assertThat(events).extracting(Staged::type, Staged::result, Staged::reason).containsExactly(
                    tuple("JourneyStarted", "Success", null),
                    tuple("EntitlementChecked", "Success", null),
                    tuple("JourneyStepReached", "Success", null),
                    tuple("EmailVerificationCodeRequested", "Success", null),
                    tuple("EmailVerificationCodeChecked", "Denied", "InvalidCode"),
                    tuple("JourneyStepReached", "Success", null),
                    tuple("EmailVerificationCodeChecked", "Success", null),
                    tuple("IssuanceRequestConfirmed", "Success", null),
                    tuple("JourneyCompleted", "Success", null),
                    tuple("PortalIssuanceRequested", "Success", null),
                    tuple("IssuanceRequestSaved", "Success", null),
                    tuple("JourneyEnded", "Success", null));
            assertThat(events).allSatisfy(event -> {
                assertThat(event.tenant()).isEqualTo("sandbox");
                assertThat(event.status()).isEqualTo("PENDING");
                assertThat(event.correlationId()).isEqualTo(journey.toString());
                assertThat(event.actorKind()).isEqualTo("Holder");
                assertThat(event.actorId()).isEqualTo(holder.ref().value());
                assertThat(event.payload().get("resource").asText()).isEqualTo("journey:" + journey);
                assertThat(event.payload().get("event_version").asText()).isEqualTo("2.7.0");
                assertThat(event.payload().get("source").asText()).isEqualTo("issuance-portal");
            });
        }

        @Test
        void journey_fromOpeningToEnd_putsNoPersonalDataNorSecretInItsEvents() throws Exception {
            // Arrange
            TestHolder holder = TestHolder.of(SANDBOX, holderRefs);

            // Act
            completeAndEnd(holder);

            // Assert
            String payloads = outbox().stream().map(event -> event.payload().toString()).reduce("", String::concat);
            assertThat(payloads).isNotEmpty()
                    .doesNotContain(EMAIL, TOKEN_EMAIL, holder.subject(), RecordingEmailCodeMailer.codeOf(mailer.last()),
                            "openid-credential-offer", ACCESS_TOKEN, "given_name", "family_name");
        }

        @Test
        void journey_fromOpeningToEnd_writesNoAuditLogNorError() throws Exception {
            // Arrange
            TestHolder holder = TestHolder.of(SANDBOX, holderRefs);

            // Act
            completeAndEnd(holder);

            // Assert
            assertThat(logs.events()).isNotEmpty().allSatisfy(line -> {
                assertThat(line.getLoggerName()).doesNotStartWith("audit.");
                assertThat(line.getLevel()).isNotEqualTo(Level.ERROR);
            });
        }
    }

    @Nested
    @DisplayName("EC-01 to EC-05 — other paths")
    class OtherPaths {

        @Test
        void openJourney_twiceBySameHolder_leavesOneStartedEvent() throws Exception {
            // Arrange
            TestHolder holder = TestHolder.of(SANDBOX, holderRefs);
            open(holder).andExpect(status().isCreated());

            // Act
            open(holder).andExpect(status().isOk());

            // Assert
            assertThat(outbox()).extracting(Staged::type).containsExactly("JourneyStarted");
        }

        @Test
        void sendCode_tooSoon_keepsTheRefusalEvent() throws Exception {
            // Arrange
            TestHolder holder = entitled(TestHolder.of(SANDBOX, holderRefs));
            sendCode(holder).andExpect(status().is2xxSuccessful());

            // Act
            ResultActions response = sendCode(holder);

            // Assert
            response.andExpect(status().isTooManyRequests());
            assertThat(outbox()).last().satisfies(event -> {
                assertThat(event.type()).isEqualTo("EmailVerificationCodeRequested");
                assertThat(event.result()).isEqualTo("Denied");
                assertThat(event.reason()).isEqualTo("ResendTooSoon");
            });
        }

        @Test
        void checkCode_overTheLimitOfTheAddress_leavesARefusalOutsideAnyJourney() throws Exception {
            // Arrange: an address of its own, since the limit is shared by the whole context.
            TestHolder holder = TestHolder.of(SANDBOX, holderRefs);
            RequestPostProcessor address = request -> {
                request.setRemoteAddr("203.0.113.20");
                return request;
            };
            for (int i = 0; i < 20; i++) {
                mvc.perform(codeCheck(holder, "12ab").with(address)).andExpect(status().isBadRequest());
            }

            // Act
            ResultActions response = mvc.perform(codeCheck(holder, "123456").with(address));

            // Assert
            response.andExpect(status().isTooManyRequests());
            assertThat(outbox()).singleElement().satisfies(event -> {
                assertThat(event.type()).isEqualTo("EmailVerificationCodeChecked");
                assertThat(event.tenant()).isEqualTo("sandbox");
                assertThat(event.result()).isEqualTo("Denied");
                assertThat(event.reason()).isEqualTo("TooManyRequests");
                assertThat(event.actorId()).isEqualTo(holder.ref().value());
                assertThat(event.correlationId()).isNotBlank();
                assertThat(event.payload().get("resource").asText()).startsWith("email-verification:");
            });
        }

        @Test
        void withdrawal_journeyInProgress_leavesACancellationByTheHolder() throws Exception {
            // Arrange
            TestHolder holder = TestHolder.of(SANDBOX, holderRefs);
            open(holder).andExpect(status().isCreated());

            // Act
            mvc.perform(call(holder, "/journey/withdrawal")).andExpect(status().is2xxSuccessful());

            // Assert
            assertThat(outbox()).last().satisfies(event -> {
                assertThat(event.type()).isEqualTo("JourneyWithdrawn");
                assertThat(event.actorKind()).isEqualTo("Holder");
                assertThat(event.payload().get("details").get("withdrawal_reason").asText()).isEqualTo("cancelled");
            });
        }

        @Test
        void expireInactive_withoutARequest_leavesAnExpiryByThePortal() throws Exception {
            // Arrange
            TestHolder holder = TestHolder.of(SANDBOX, holderRefs);
            open(holder).andExpect(status().isCreated());
            UUID journey = journeyOf(holder);
            jdbc.sql("UPDATE \"sandbox_issuance_portal\".journey SET last_activity = now() - interval '1 hour' "
                    + "WHERE id = :id").param("id", journey).update();

            // Act
            journeys.expireInactive(SANDBOX);

            // Assert
            assertThat(outbox()).filteredOn(event -> event.correlationId().equals(journey.toString())).last()
                    .satisfies(event -> {
                        assertThat(event.type()).isEqualTo("JourneyWithdrawn");
                        assertThat(event.tenant()).isEqualTo("sandbox");
                        assertThat(event.actorKind()).isEqualTo("System");
                        assertThat(event.actorId()).isEqualTo("issuance-portal");
                    });
        }

        @Test
        void dispute_checkedRequest_leavesTheNotice() throws Exception {
            // Arrange
            TestHolder holder = entitled(TestHolder.of(SANDBOX, holderRefs));

            // Act
            mvc.perform(call(holder, "/entitlement/requests/r1/dispute")).andExpect(status().isNoContent());

            // Assert
            assertThat(outbox()).last().satisfies(event -> {
                assertThat(event.type()).isEqualTo("RequestDataDisputed");
                assertThat(event.payload().get("details").get("request_id").asText()).isEqualTo("r1");
                assertThat(event.payload().get("details").get("notice").asText()).isEqualTo("not_supported");
            });
        }

        @Test
        void incident_sentWithoutToken_leavesAnEventOfThePortalWithoutTheForm() throws Exception {
            // Act
            ResultActions response = sendIncident();

            // Assert
            response.andExpect(status().isAccepted());
            assertThat(outbox()).singleElement().satisfies(event -> {
                assertThat(event.type()).isEqualTo("SupportIncidentDelivered");
                assertThat(event.actorKind()).isEqualTo("System");
                assertThat(event.payload().get("resource").asText()).startsWith("incident:");
                assertThat(event.payload().toString()).doesNotContain("Elena", "600000000", "Cannot sign in",
                        "secret description", EMAIL, SUPPORT_EMAIL);
            });
        }
    }

    @Nested
    @DisplayName("EC-04 — two confirmations at the same time")
    class ParallelConfirmations {

        @Test
        void confirmation_twiceAtOnce_leavesOneIssuanceRequestAndOneCompletion() throws Exception {
            // Arrange
            WIRE.stubFor(post(urlEqualTo(ISSUANCES_PATH)).willReturn(issued().withFixedDelay(500)));
            TestHolder holder = verified(TestHolder.of(SANDBOX, holderRefs));
            CyclicBarrier together = new CyclicBarrier(2);

            // Act
            List<Integer> answers = new ArrayList<>();
            try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
                List<Future<Integer>> calls = new ArrayList<>();
                for (int i = 0; i < 2; i++) {
                    calls.add(pool.submit(() -> {
                        together.await(10, TimeUnit.SECONDS);
                        return mvc.perform(confirmation(holder)).andReturn().getResponse().getStatus();
                    }));
                }
                for (Future<Integer> answer : calls) {
                    answers.add(answer.get(30, TimeUnit.SECONDS));
                }
            }

            // Assert
            assertThat(answers).containsExactly(200, 200);
            // Both reached the Issuer: neither had recorded the process when the other asked.
            assertThat(requestsTo(ISSUANCES_PATH)).hasSize(2);
            assertThat(outbox()).filteredOn(event -> event.type().equals("PortalIssuanceRequested")).hasSize(1);
            assertThat(outbox()).filteredOn(event -> event.type().equals("JourneyCompleted")).hasSize(1);
            // EUD-419 EC-05: each call of the holder is a confirmation.
            assertThat(confirmations()).hasSize(2).allSatisfy(event -> {
                assertThat(event.result()).isEqualTo("Success");
                assertThat(event.payload().at("/details/has_process").asBoolean(true)).isFalse();
            });
        }
    }

    @Nested
    @DisplayName("EUD-419 — the holder's confirmation")
    class Confirmation {

        @Test
        @DisplayName("AC-01, AC-02 — an accepted confirmation")
        void confirmation_availableRequest_leavesOnlyTheRequestBeforeTheIssuanceRequest() throws Exception {
            // Arrange
            TestHolder holder = verified(TestHolder.of(SANDBOX, holderRefs));

            // Act
            ResultActions response = mvc.perform(confirmation(holder));

            // Assert
            response.andExpect(status().isOk());
            assertThat(confirmations()).singleElement().satisfies(event -> {
                assertThat(event.result()).isEqualTo("Success");
                assertThat(event.payload().get("action").asText()).isEqualTo("ConfirmIssuanceRequest");
                assertThat(event.payload().get("resource").asText()).isEqualTo("journey:" + journeyOf(holder));
                assertThat(event.actorKind()).isEqualTo("Holder");
                assertThat(event.actorId()).isEqualTo(holder.ref().value());
                assertThat(event.payload().get("details"))
                        .isEqualTo(json("{\"request_id\": \"r1\", \"has_process\": false}"));
            });
            assertThat(outbox()).extracting(Staged::type)
                    .containsSubsequence("IssuanceRequestConfirmed", "PortalIssuanceRequested");
        }

        @Test
        @DisplayName("AC-05 — a request with its process and its address expired")
        void confirmation_requestWhoseAddressExpired_leavesAConfirmationWithProcess() throws Exception {
            // Arrange
            TestHolder holder = verified(TestHolder.of(SANDBOX, holderRefs));
            mvc.perform(confirmation(holder)).andExpect(status().isOk());
            UUID process = processOf(holder);
            expireTheOfferOf(holder);
            jdbc.sql("DELETE FROM public.audit_outbox").update();

            // Act
            ResultActions response = mvc.perform(confirmation(holder));

            // Assert
            response.andExpect(status().isOk()).andExpect(jsonPath("$.credential_offer_uri").value(OFFER));
            assertThat(requestsTo(ISSUANCES_PATH + "/" + process + "/credential-offer")).hasSize(1);
            assertThat(processOf(holder)).isEqualTo(process);
            assertThat(outbox()).extracting(Staged::type, Staged::result).containsExactly(
                    tuple("IssuanceRequestConfirmed", "Success"), tuple("OfferRenewalRequested", "Success"));
            assertThat(confirmations().getFirst().payload().get("details"))
                    .isEqualTo(json("{\"request_id\": \"r1\", \"has_process\": true}"));
            assertThat(requestsTo(ISSUANCES_PATH)).hasSize(1);
        }

        @Test
        @DisplayName("AC-06 — the event cannot be queued")
        void confirmation_outboxRejectsTheConfirmation_isUnavailableAndNothingIsKeptNorAsked() throws Exception {
            // Arrange
            TestHolder holder = verified(TestHolder.of(SANDBOX, holderRefs));
            reject("IssuanceRequestConfirmed");

            // Act
            ResultActions response = mvc.perform(confirmation(holder));

            // Assert
            assertRefusedWithoutATrace(holder, response);
            assertNoPersonalDataInTheLog(holder);
        }

        @Test
        @DisplayName("ES-02 — the transaction fails at commit with the event queued")
        void confirmation_outboxFailsAtCommit_isUnavailableAndNothingIsKeptNorAsked() throws Exception {
            // Arrange
            TestHolder holder = verified(TestHolder.of(SANDBOX, holderRefs));
            rejectAtCommit("IssuanceRequestConfirmed");

            // Act
            ResultActions response = mvc.perform(confirmation(holder));

            // Assert
            assertRefusedWithoutATrace(holder, response);
        }

        @Test
        @DisplayName("AC-06 — the holder can confirm once the outbox works again")
        void confirmation_afterTheOutboxRecovers_givesTheOffer() throws Exception {
            // Arrange
            TestHolder holder = verified(TestHolder.of(SANDBOX, holderRefs));
            reject("IssuanceRequestConfirmed");
            mvc.perform(confirmation(holder)).andExpect(status().isServiceUnavailable());
            restoreOutbox();

            // Act
            ResultActions response = mvc.perform(confirmation(holder));

            // Assert
            response.andExpect(status().isOk());
            assertThat(confirmations()).hasSize(1);
        }

        @Test
        @DisplayName("AC-03 — the email is not verified")
        void confirmation_emailNotVerified_leavesOnlyTheRequestAndTheReason() throws Exception {
            // Arrange
            TestHolder holder = entitled(TestHolder.of(SANDBOX, holderRefs));

            // Act
            ResultActions response = mvc.perform(confirmation(holder));

            // Assert
            assertDenied(holder, response, "r1", "EmailNotVerified");
            assertThat(requestsTo(ISSUANCES_PATH)).isEmpty();
            assertThat(sessions.read(SANDBOX, journeyOf(holder), Section.ISSUANCE)).isEmpty();
        }

        @Test
        @DisplayName("EC-01 — the request is not one of the journey")
        void confirmation_unknownRequest_leavesRequestNotAvailable() throws Exception {
            // Arrange
            TestHolder holder = verified(TestHolder.of(SANDBOX, holderRefs));

            // Act
            ResultActions response = mvc.perform(confirmation(holder, "r9"));

            // Assert
            assertDenied(holder, response, "r9", "RequestNotAvailable");
            assertThat(requestsTo(ISSUANCES_PATH)).isEmpty();
        }

        @Test
        @DisplayName("AC-04 — the QR still works, and then the request is saved")
        void confirmation_requestInOfferOrSaved_leavesRequestNotAvailableAndAsksNothing() throws Exception {
            // Arrange
            TestHolder holder = verified(TestHolder.of(SANDBOX, holderRefs));
            mvc.perform(confirmation(holder)).andExpect(status().isOk());
            jdbc.sql("DELETE FROM public.audit_outbox").update();
            int asked = requestsToAnySystem();

            // Act
            ResultActions withItsQr = mvc.perform(confirmation(holder));

            // Assert
            assertDenied(holder, withItsQr, "r1", "RequestNotAvailable");

            // Arrange
            mvc.perform(call(holder, "/journey/requests/r1/saved")).andExpect(status().isNoContent());
            jdbc.sql("DELETE FROM public.audit_outbox").update();

            // Act
            ResultActions saved = mvc.perform(confirmation(holder));

            // Assert
            assertDenied(holder, saved, "r1", "RequestNotAvailable");
            assertThat(requestsToAnySystem()).isEqualTo(asked);
        }

        @Test
        @DisplayName("AC-07, EC-04 — a call that reaches no journey")
        void confirmation_withoutRequestOrJourney_leavesNoConfirmation() throws Exception {
            // Arrange
            TestHolder holder = verified(TestHolder.of(SANDBOX, holderRefs));
            TestHolder withoutJourney = TestHolder.of(SANDBOX, holderRefs);

            // Act
            mvc.perform(confirmation(holder, "")).andExpect(status().isBadRequest());
            mvc.perform(confirmation(withoutJourney)).andExpect(status().isGone());

            // Assert
            assertThat(confirmations()).isEmpty();
        }

        @Test
        @DisplayName("AC-07, AD-26 — a value that is no request id: neither an event nor a line with it")
        void confirmation_malformedRequestId_leavesNoEventAndDoesNotLogTheValue() throws Exception {
            // Arrange
            TestHolder holder = verified(TestHolder.of(SANDBOX, holderRefs));
            logs.events().clear();

            for (String value : MalformedRequestIds.all()) {
                // Act
                ResultActions response = mvc.perform(confirmation(holder).content(MalformedRequestIds.body(value)));

                // Assert
                response.andExpect(status().isBadRequest()).andExpect(jsonPath("$.type").value("bad_request"));
            }
            assertThat(confirmations()).isEmpty();
            assertThat(logs.text()).doesNotContain(MalformedRequestIds.REVEALING);
            assertThat(logs.events()).noneMatch(line -> line.getLevel() == Level.ERROR);
        }

        @Test
        @DisplayName("ES-01 — the refusal cannot be queued")
        void confirmation_outboxRejectsTheRefusal_answersTheRefusalAndLogsTheFailure() throws Exception {
            // Arrange
            TestHolder holder = verified(TestHolder.of(SANDBOX, holderRefs));
            Map<String, Object> before = rowOf(holder);
            reject("IssuanceRequestConfirmed");
            logs.events().clear();

            // Act
            ResultActions response = mvc.perform(confirmation(holder, "r9"));

            // Assert
            response.andExpect(status().isConflict()).andExpect(jsonPath("$.type").value("step_not_allowed"));
            assertThat(confirmations()).isEmpty();
            assertThat(rowOf(holder)).isEqualTo(before);
            assertThat(logs.events()).filteredOn(line -> line.getLevel() == Level.ERROR)
                    .extracting(line -> line.getFormattedMessage())
                    .containsExactly("Could not record the refused confirmation of journey " + journeyOf(holder));
            assertNoPersonalDataInTheLog(holder);
        }

        /** The session holds the identity and the verified email: none of it, nor the holder, reaches a line. */
        private void assertNoPersonalDataInTheLog(TestHolder holder) {
            HolderIdentity identity = HolderIdentity.fromJson(
                    sessions.read(SANDBOX, journeyOf(holder), Section.IDENTITY).orElseThrow());
            assertThat(sessions.read(SANDBOX, journeyOf(holder), Section.EMAIL).orElseThrow()).contains(EMAIL);
            assertThat(logs.text()).doesNotContain(EMAIL, TOKEN_EMAIL, holder.subject(), holder.ref().value(),
                    identity.givenName(), identity.familyName(), identity.personalIdentifier().value());
        }

        private void assertDenied(TestHolder holder, ResultActions response, String requestId, String reason)
                throws Exception {
            response.andExpect(status().isConflict()).andExpect(jsonPath("$.type").value("step_not_allowed"));
            assertThat(confirmations()).singleElement().satisfies(event -> {
                assertThat(event.result()).isEqualTo("Denied");
                assertThat(event.reason()).isEqualTo(reason);
                assertThat(event.payload().get("resource").asText()).isEqualTo("journey:" + journeyOf(holder));
                assertThat(event.actorKind()).isEqualTo("Holder");
                assertThat(event.actorId()).isEqualTo(holder.ref().value());
                assertThat(event.payload().get("details")).isEqualTo(json("{\"request_id\": \"" + requestId + "\"}"));
            });
        }

        private void assertRefusedWithoutATrace(TestHolder holder, ResultActions response) throws Exception {
            response.andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.type").value("service_unavailable"));
            assertThat(requestsTo(ISSUANCES_PATH)).isEmpty();
            assertThat(sessions.read(SANDBOX, journeyOf(holder), Section.ISSUANCE)).isEmpty();
            assertThat(rowOf(holder)).containsEntry("state", "in_progress").containsEntry("step", "email_verified");
            assertThat(processOf(holder)).isNull();
            assertThat(outbox()).extracting(Staged::type)
                    .doesNotContain("IssuanceRequestConfirmed", "PortalIssuanceRequested");
        }

        private void expireTheOfferOf(TestHolder holder) {
            IssuanceRecord section = IssuanceRecord.fromJson(
                    sessions.read(SANDBOX, journeyOf(holder), Section.ISSUANCE).orElseThrow());
            IssuanceRecord.Entry entry = section.entry("r1").orElseThrow();
            sessions.write(SANDBOX, journeyOf(holder), Section.ISSUANCE, section.with("r1",
                    new IssuanceRecord.Entry(entry.idempotencyKey(), entry.email(), entry.credentialOfferUri(),
                            clock.instant().minusSeconds(1), null, null)).toJson());
        }
    }

    @Nested
    @DisplayName("AC-02, ES-01 — a failing outbox")
    class FailingOutbox {

        @Test
        void openJourney_outboxRejectsTheEvent_leavesNoJourney() throws Exception {
            // Arrange
            TestHolder holder = TestHolder.of(SANDBOX, holderRefs);
            reject("JourneyStarted");

            // Act
            ResultActions response = open(holder);

            // Assert
            response.andExpect(status().is5xxServerError());
            assertThat(sessions.journeyOf(SANDBOX, holder.ref())).isEmpty();
            assertThat(outbox()).isEmpty();
        }

        @Test
        void confirmation_outboxRejectsTheCompletion_undoesTheJourneyChange() throws Exception {
            // Arrange
            TestHolder holder = verified(TestHolder.of(SANDBOX, holderRefs));
            reject("JourneyCompleted");

            // Act
            ResultActions response = mvc.perform(confirmation(holder));

            // Assert
            response.andExpect(status().is5xxServerError());
            assertThat(rowOf(holder)).containsEntry("state", "in_progress").containsEntry("step", "email_verified");
            assertThat(processOf(holder)).isNull();
            assertThat(outbox()).extracting(Staged::type)
                    .contains("PortalIssuanceRequested")
                    .doesNotContain("JourneyCompleted");
        }

        @Test
        void openJourney_outboxFailsAtCommitWithTheEventQueued_undoesTheJourneyAndItsEvent() throws Exception {
            // Arrange
            TestHolder holder = TestHolder.of(SANDBOX, holderRefs);
            rejectAtCommit("JourneyStarted");

            // Act
            ResultActions response = open(holder);

            // Assert
            response.andExpect(status().is5xxServerError());
            assertThat(sessions.journeyOf(SANDBOX, holder.ref())).isEmpty();
            assertThat(outbox()).isEmpty();
        }

        @Test
        void confirmation_outboxFailsAtCommitWithTheCompletionQueued_undoesTheJourneyChangeAndItsEvent()
                throws Exception {
            // Arrange
            TestHolder holder = verified(TestHolder.of(SANDBOX, holderRefs));
            rejectAtCommit("JourneyCompleted");

            // Act
            ResultActions response = mvc.perform(confirmation(holder));

            // Assert
            response.andExpect(status().is5xxServerError());
            assertThat(rowOf(holder)).containsEntry("state", "in_progress").containsEntry("step", "email_verified");
            assertThat(processOf(holder)).isNull();
            assertThat(outbox()).extracting(Staged::type).doesNotContain("JourneyCompleted");
        }

        @Test
        void confirmation_outboxRejectsTheIssuanceRequest_stillGivesTheOffer() throws Exception {
            // Arrange
            TestHolder holder = verified(TestHolder.of(SANDBOX, holderRefs));
            reject("PortalIssuanceRequested");

            // Act
            ResultActions response = mvc.perform(confirmation(holder));

            // Assert
            response.andExpect(status().isOk());
            assertThat(rowOf(holder)).containsEntry("state", "completed");
            assertThat(outbox()).extracting(Staged::type)
                    .contains("JourneyCompleted")
                    .doesNotContain("PortalIssuanceRequested");
        }
    }

    /** The insert of the event fails. */
    private void reject(String eventType) {
        createRejection();
        jdbc.sql("CREATE TRIGGER reject_event BEFORE INSERT ON public.audit_outbox FOR EACH ROW "
                + "EXECUTE FUNCTION public.reject_audit_event('" + eventType + "')").update();
    }

    /** The event is inserted, and the transaction fails when it commits: the event is already in the outbox. */
    private void rejectAtCommit(String eventType) {
        createRejection();
        jdbc.sql("CREATE CONSTRAINT TRIGGER reject_at_commit AFTER INSERT ON public.audit_outbox "
                + "DEFERRABLE INITIALLY DEFERRED FOR EACH ROW "
                + "EXECUTE FUNCTION public.reject_audit_event('" + eventType + "')").update();
    }

    private void createRejection() {
        jdbc.sql("CREATE OR REPLACE FUNCTION public.reject_audit_event() RETURNS trigger LANGUAGE plpgsql AS "
                + "'BEGIN IF NEW.event_type = TG_ARGV[0] THEN RAISE EXCEPTION ''outbox unavailable''; END IF; "
                + "RETURN NEW; END'").update();
    }

    /** What the outbox keeps. Every event is also checked against the catalogue, so each test proves AC-05 too. */
    private List<Staged> outbox() {
        List<Staged> staged = jdbc.sql("SELECT event_type, tenant, status, correlation_id, payload::text AS payload "
                        + "FROM public.audit_outbox ORDER BY created_at")
                .query((rs, row) -> new Staged(rs.getString("event_type"), rs.getString("tenant"),
                        rs.getString("status"), rs.getString("correlation_id"), json(rs.getString("payload"))))
                .list();
        staged.forEach(event -> IssuancePortalCatalogue.assertConforms(event.payload()));
        return staged;
    }

    private List<Staged> confirmations() {
        return outbox().stream().filter(event -> event.type().equals("IssuanceRequestConfirmed")).toList();
    }

    private static JsonNode json(String payload) {
        try {
            return JSON.readTree(payload);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
