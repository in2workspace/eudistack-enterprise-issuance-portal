package es.in2.issuanceportal.journey.application;

import es.in2.issuanceportal.journey.InMemoryOnboardingTickets;
import es.in2.issuanceportal.journey.domain.config.ServiceSettings;
import es.in2.issuanceportal.journey.domain.config.Onboarding;
import es.in2.issuanceportal.journey.application.port.OnboardingTickets;
import es.in2.issuanceportal.journey.application.port.OnboardingTicketException;
import es.in2.issuanceportal.journey.application.port.OnboardingTicket;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.junit.jupiter.params.provider.EnumSource;
import java.util.concurrent.atomic.AtomicBoolean;
import es.in2.issuanceportal.MutableClock;
import es.in2.issuanceportal.journey.InMemoryJourneyRepository;
import es.in2.issuanceportal.journey.RecordingEmailCodeMailer;
import es.in2.issuanceportal.journey.RecordingJourneyAuditTrail;
import es.in2.issuanceportal.journey.api.JourneyProgress;
import es.in2.issuanceportal.journey.application.port.EmailCodeCheckRateLimit;
import es.in2.issuanceportal.journey.application.port.EmailCodeRateLimit;
import es.in2.issuanceportal.journey.application.port.JourneyAuditTrail;
import es.in2.issuanceportal.journey.application.port.JourneyAuditTrail.EmailCodeOutcome;
import es.in2.issuanceportal.journey.domain.EmailLanguage;
import es.in2.issuanceportal.journey.domain.EmailVerification;
import es.in2.issuanceportal.journey.domain.Journey;
import es.in2.issuanceportal.journey.domain.JourneyClosedException;
import es.in2.issuanceportal.journey.domain.JourneyState;
import es.in2.issuanceportal.journey.domain.JourneyStep;
import es.in2.issuanceportal.journey.domain.config.LegalLinks;
import es.in2.issuanceportal.journey.domain.config.PortalConfig;
import es.in2.issuanceportal.journey.domain.config.Support;
import es.in2.issuanceportal.session.InMemoryJourneySessions;
import es.in2.issuanceportal.session.api.EmailRecord;
import es.in2.issuanceportal.session.api.EmailVerificationRecord;
import es.in2.issuanceportal.session.EntitlementRecords;
import es.in2.issuanceportal.session.api.EntitlementRecord;
import es.in2.issuanceportal.session.api.HolderIdentity;
import es.in2.issuanceportal.session.api.IdentifierType;
import es.in2.issuanceportal.session.api.PersonalIdentifier;
import es.in2.issuanceportal.session.api.Section;
import es.in2.issuanceportal.session.Holders;
import es.in2.issuanceportal.session.api.HolderRef;
import es.in2.issuanceportal.shared.error.ProblemCode;
import es.in2.issuanceportal.shared.error.ProblemException;
import es.in2.issuanceportal.shared.tenant.TenantId;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.transaction.support.TransactionOperations;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@ExtendWith(OutputCaptureExtension.class)
class EmailVerificationServiceTest {

    private static final TenantId CGCOM = new TenantId("cgcom");
    private static final String EMAIL = "Elena.Ruiz@example.test";
    private static final String CLIENT = "203.0.113.7";
    private static final Instant START = Instant.parse("2026-11-11T10:00:00Z");

    /** The limit per client address, in the hands of the test. */
    private static final class ClientLimit implements EmailCodeRateLimit {

        private final AtomicInteger consumed = new AtomicInteger();
        private final AtomicInteger givenBack = new AtomicInteger();
        private volatile Duration deniedFor;

        @Override
        public Optional<Duration> tryConsume(String clientAddress) {
            if (deniedFor != null) {
                return Optional.of(deniedFor);
            }
            consumed.incrementAndGet();
            return Optional.empty();
        }

        @Override
        public void giveBack(String clientAddress) {
            givenBack.incrementAndGet();
        }
    }

    /** The limit of checks per client address, in the hands of the test. */
    private static final class CheckLimit implements EmailCodeCheckRateLimit {

        private final AtomicInteger consumed = new AtomicInteger();
        private volatile Duration deniedFor;

        @Override
        public Optional<Duration> tryConsume(String clientAddress) {
            if (deniedFor != null) {
                return Optional.of(deniedFor);
            }
            consumed.incrementAndGet();
            return Optional.empty();
        }
    }

    private final InMemoryJourneySessions sessions = new InMemoryJourneySessions();
    private final InMemoryJourneyRepository journeys = new InMemoryJourneyRepository(sessions);
    private final MutableClock clock = new MutableClock(START);
    private final RecordingJourneyAuditTrail trail = new RecordingJourneyAuditTrail();
    private final JourneyService journey = new JourneyService(journeys, sessions, trail,
            TransactionOperations.withoutTransaction(), TransactionOperations.withoutTransaction(), clock);
    private final RecordingEmailCodeMailer mailer = new RecordingEmailCodeMailer();
    private final ClientLimit clientLimit = new ClientLimit();
    private final CheckLimit checkLimit = new CheckLimit();
    private final Map<TenantId, PortalConfig> configs = new HashMap<>();
    private final AtomicBoolean inTransaction = new AtomicBoolean();
    private final InMemoryOnboardingTickets tickets = new InMemoryOnboardingTickets(clock);
    private final AtomicBoolean emailCheckedInTransaction = new AtomicBoolean();
    private final OnboardingTickets trackedTickets = new OnboardingTickets() {
        @Override
        public OnboardingTicket request(TenantId tenant, String url, String email, String offer, Duration expiresIn,
                                        String personRef) {
            return tickets.request(tenant, url, email, offer, expiresIn, personRef);
        }

        @Override
        public boolean emailAvailable(TenantId tenant, String url, String email, String personRef) {
            emailCheckedInTransaction.compareAndSet(false, inTransaction.get());
            return tickets.emailAvailable(tenant, url, email, personRef);
        }

        @Override
        public Status status(TenantId tenant, String url, UUID ticketId) {
            return tickets.status(tenant, url, ticketId);
        }

        @Override
        public Withdrawal withdraw(TenantId tenant, String url, UUID ticketId) {
            return tickets.withdraw(tenant, url, ticketId);
        }
    };
    private final TransactionOperations tracked = new TransactionOperations() {
        @Override
        public <T> T execute(TransactionCallback<T> action) {
            inTransaction.set(true);
            try {
                return action.doInTransaction(new SimpleTransactionStatus());
            } finally {
                inTransaction.set(false);
            }
        }
    };
    private final EmailVerificationService service = new EmailVerificationService(journey, journeys, sessions,
            new PortalConfigService(tenant -> Optional.ofNullable(configs.get(tenant))), mailer, clientLimit, checkLimit, trail,
            tracked, clock, trackedTickets);

    // --- AC-01, EC-01, EC-07 ---

    @Test
    @DisplayName("AC-01 — send_entitledHolder_sendsTheCodeAndKeepsItsHashNotTheCode")
    void send_entitledHolder_sendsTheCodeAndKeepsItsHashNotTheCode() {
        configs.put(CGCOM, config(Map.of()));
        HolderRef holder = entitledJourney();

        EmailVerification sent = service.send(CGCOM, holder, EMAIL, EmailLanguage.ES, CLIENT);

        assertThat(mailer.sent()).hasSize(1);
        String code = RecordingEmailCodeMailer.codeOf(mailer.last());
        assertThat(code).matches("\\d{6}");
        EmailVerificationRecord stored = stored(holder);
        assertThat(stored.pendingEmail()).isEqualTo(EMAIL);
        assertThat(stored.codeHash()).isEqualTo(EmailVerification.hash(journeyId(holder), code))
                .doesNotContain(code);
        assertThat(stored.codeExpiresAt()).isEqualTo(START.plus(Duration.ofMinutes(10)));
        assertThat(stored.attempts()).isZero();
        assertThat(stored.sends()).isEqualTo(1);
        assertThat(stored.lastSentAt()).isEqualTo(START);
        assertThat(sent.pendingEmail()).isEqualTo(EMAIL);
        assertThat(sent.resendAvailableAt()).isEqualTo(START.plusSeconds(180));
        assertThat(sent.sendsLeft()).isEqualTo(2);
        assertThat(sessions.read(CGCOM, journeyOf(holder), Section.EMAIL_VERIFICATION).orElseThrow()).doesNotContain(code);
    }

    @Test
    @DisplayName("EC-07 — send_emailWithSpacesAndCapitals_sendsToTheStrippedAddressKeepingCapitals")
    void send_emailWithSpacesAndCapitals_sendsToTheStrippedAddressKeepingCapitals() {
        configs.put(CGCOM, config(Map.of()));
        HolderRef holder = entitledJourney();

        service.send(CGCOM, holder, "  Elena.Ruiz@Example.Test \n", EmailLanguage.ES, CLIENT);

        assertThat(mailer.last().to()).isEqualTo("Elena.Ruiz@Example.Test");
        assertThat(stored(holder).pendingEmail()).isEqualTo("Elena.Ruiz@Example.Test");
    }

    @Test
    @DisplayName("AC-07 — send_journeyWithVerifiedEmail_clearsItAndVerifiesNothingUntilTheNewCode")
    void send_journeyWithVerifiedEmail_clearsItAndVerifiesNothingUntilTheNewCode() {
        configs.put(CGCOM, config(Map.of()));
        HolderRef holder = entitledJourney();
        sessions.write(CGCOM, journeyOf(holder), Section.EMAIL, new EmailRecord("old@example.test").toJson());

        service.send(CGCOM, holder, EMAIL, EmailLanguage.ES, CLIENT);

        assertThat(sessions.read(CGCOM, journeyOf(holder), Section.EMAIL)).isEmpty();
        assertThat(journeys.findById(CGCOM, journeyId(holder)).orElseThrow().step())
                .isEqualTo(JourneyStep.ENTITLEMENT_CONFIRMED);
    }

    // --- Preconditions: ES-01, ES-04, ES-05, EC-04 ---

    @Test
    @DisplayName("ES-05 — send_noEntitlement_isStepNotAllowedAndSendsNothing")
    void send_noEntitlement_isStepNotAllowedAndSendsNothing() {
        configs.put(CGCOM, config(Map.of()));
        HolderRef holder = identifiedJourney();

        assertProblem(() -> service.send(CGCOM, holder, EMAIL, EmailLanguage.ES, CLIENT),
                ProblemCode.STEP_NOT_ALLOWED);

        assertNothingSent(holder);
    }

    @Test
    void send_noIdentity_isStepNotAllowedAndSendsNothing() {
        configs.put(CGCOM, config(Map.of()));
        HolderRef holder = startJourney(CGCOM);
        sessions.clear(CGCOM, journeyOf(holder), Section.IDENTITY);

        assertProblem(() -> service.send(CGCOM, holder, EMAIL, EmailLanguage.ES, CLIENT),
                ProblemCode.STEP_NOT_ALLOWED);

        assertNothingSent(holder);
    }

    @Test
    @DisplayName("EC-12 — send_offerAlreadyDelivered_isStepNotAllowedAndSendsNothing")
    void send_offerAlreadyDelivered_isStepNotAllowedAndSendsNothing() {
        configs.put(CGCOM, config(Map.of()));
        HolderRef holder = entitledJourney();
        withIdempotencyKey(holder);
        Journey completed = journeys.findById(CGCOM, journeyId(holder)).orElseThrow();
        completed.complete(clock.instant());
        journeys.update(CGCOM, completed, JourneyState.IN_PROGRESS);

        assertProblem(() -> service.send(CGCOM, holder, EMAIL, EmailLanguage.ES, CLIENT),
                ProblemCode.STEP_NOT_ALLOWED);

        assertThat(mailer.sent()).isEmpty();
        assertThat(clientLimit.consumed).hasValue(0);
    }

    @Test
    @DisplayName("EC-12 — send_aRequestHasItsKeyButNoOfferYet_isStepNotAllowedAndSendsNothing")
    void send_aRequestHasItsKeyButNoOfferYet_isStepNotAllowedAndSendsNothing() {
        configs.put(CGCOM, config(Map.of()));
        HolderRef holder = entitledJourney();
        withIdempotencyKey(holder);

        assertProblem(() -> service.send(CGCOM, holder, EMAIL, EmailLanguage.ES, CLIENT),
                ProblemCode.STEP_NOT_ALLOWED);

        assertThat(mailer.sent()).isEmpty();
        assertThat(clientLimit.consumed).hasValue(0);
    }

    @Test
    @DisplayName("EC-12 — send_issuanceSectionThatCannotBeRead_isStepNotAllowed")
    void send_issuanceSectionThatCannotBeRead_isStepNotAllowed() {
        configs.put(CGCOM, config(Map.of()));
        HolderRef holder = entitledJourney();
        sessions.write(CGCOM, journeyId(holder), Section.ISSUANCE, "{\"idempotency_key\":\"" + UUID.randomUUID() + "\"}");

        assertProblem(() -> service.send(CGCOM, holder, EMAIL, EmailLanguage.ES, CLIENT),
                ProblemCode.STEP_NOT_ALLOWED);

        assertThat(mailer.sent()).isEmpty();
    }

    /** A request of the journey has its idempotency key: the first confirmation started. */
    private void withIdempotencyKey(HolderRef holder) {
        sessions.write(CGCOM, journeyId(holder), Section.ISSUANCE, es.in2.issuanceportal.session.api.IssuanceRecord.empty()
                .with("r1", es.in2.issuanceportal.session.api.IssuanceRecord.Entry.withKey(UUID.randomUUID(), EMAIL))
                .toJson());
    }

    @Test
    @DisplayName("ES-04 — send_withdrawnJourney_isJourneyClosed")
    void send_withdrawnJourney_isJourneyClosed() {
        configs.put(CGCOM, config(Map.of()));
        HolderRef holder = entitledJourney();
        journey.cancel(CGCOM, holder);

        assertThatThrownBy(() -> service.send(CGCOM, holder, EMAIL, EmailLanguage.ES, CLIENT))
                .isInstanceOf(JourneyClosedException.class);

        assertThat(mailer.sent()).isEmpty();
    }

    @Test
    @DisplayName("ES-04 — send_inactiveJourney_isClosedAndSendsNothing")
    void send_inactiveJourney_isClosedAndSendsNothing() {
        configs.put(CGCOM, config(Map.of()));
        HolderRef holder = entitledJourney();
        clock.advance(Journey.INACTIVITY_LIMIT.plusSeconds(1));

        assertThatThrownBy(() -> service.send(CGCOM, holder, EMAIL, EmailLanguage.ES, CLIENT))
                .isInstanceOf(JourneyClosedException.class);

        assertThat(mailer.sent()).isEmpty();
    }

    @Test
    @DisplayName("ES-01 — send_noEmail_isEmailRequiredAndCountsForNoLimit")
    void send_noEmail_isEmailRequiredAndCountsForNoLimit() {
        configs.put(CGCOM, config(Map.of()));
        HolderRef holder = entitledJourney();

        assertProblem(() -> service.send(CGCOM, holder, null, EmailLanguage.ES, CLIENT), ProblemCode.EMAIL_REQUIRED);
        assertProblem(() -> service.send(CGCOM, holder, "  ", EmailLanguage.ES, CLIENT), ProblemCode.EMAIL_REQUIRED);

        assertNothingSent(holder);
        assertThat(clientLimit.consumed).hasValue(0);
        assertThat(trail.emailCodeRequests()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"not-an-email", "a@b", "two@@example.test"})
    @DisplayName("ES-01 — send_malformedEmail_isEmailInvalidAndCountsForNoLimit")
    void send_malformedEmail_isEmailInvalidAndCountsForNoLimit(String email) {
        configs.put(CGCOM, config(Map.of()));
        HolderRef holder = entitledJourney();

        assertProblem(() -> service.send(CGCOM, holder, email, EmailLanguage.ES, CLIENT), ProblemCode.EMAIL_INVALID);

        assertNothingSent(holder);
        assertThat(clientLimit.consumed).hasValue(0);
    }

    @Test
    @DisplayName("ES-01 — send_emailOver254Characters_isEmailInvalid")
    void send_emailOver254Characters_isEmailInvalid() {
        configs.put(CGCOM, config(Map.of()));
        HolderRef holder = entitledJourney();

        assertProblem(() -> service.send(CGCOM, holder, "a".repeat(250) + "@example.test", EmailLanguage.ES, CLIENT),
                ProblemCode.EMAIL_INVALID);

        assertNothingSent(holder);
    }

    // --- Limits: AC-04, AC-05 ---

    @Test
    @DisplayName("AC-04 — send_beforeThreeMinutes_isResendTooSoonWithTheSecondsLeftAndKeepsThePreviousCode")
    void send_beforeThreeMinutes_isResendTooSoonWithTheSecondsLeftAndKeepsThePreviousCode() {
        configs.put(CGCOM, config(Map.of()));
        HolderRef holder = entitledJourney();
        service.send(CGCOM, holder, EMAIL, EmailLanguage.ES, CLIENT);
        String firstSection = sessions.read(CGCOM, journeyOf(holder), Section.EMAIL_VERIFICATION).orElseThrow();
        clock.advance(Duration.ofSeconds(100));

        assertThatThrownBy(() -> service.send(CGCOM, holder, EMAIL, EmailLanguage.ES, CLIENT))
                .isInstanceOfSatisfying(ProblemException.class, e -> {
                    assertThat(e.problem()).isEqualTo(ProblemCode.RESEND_TOO_SOON);
                    assertThat(e.retryAfter()).contains(Duration.ofSeconds(80));
                });

        assertThat(mailer.sent()).hasSize(1);
        assertThat(sessions.read(CGCOM, journeyOf(holder), Section.EMAIL_VERIFICATION)).contains(firstSection);
        assertThat(clientLimit.consumed).hasValue(1);
        assertThat(trail.emailCodeRequests()).extracting(event -> event.result())
                .containsExactly(EmailCodeOutcome.SENT, EmailCodeOutcome.RESEND_TOO_SOON);
    }

    @Test
    @DisplayName("AC-04 — send_afterThreeMinutes_sendsANewCodeThatReplacesThePrevious")
    void send_afterThreeMinutes_sendsANewCodeThatReplacesThePrevious() {
        configs.put(CGCOM, config(Map.of()));
        HolderRef holder = entitledJourney();
        service.send(CGCOM, holder, EMAIL, EmailLanguage.ES, CLIENT);
        String firstHash = stored(holder).codeHash();
        clock.advance(Duration.ofSeconds(180));

        EmailVerification second = service.send(CGCOM, holder, "other@example.test", EmailLanguage.ES, CLIENT);

        assertThat(mailer.sent()).hasSize(2);
        assertThat(mailer.last().to()).isEqualTo("other@example.test");
        EmailVerificationRecord stored = stored(holder);
        assertThat(stored.codeHash()).isNotEqualTo(firstHash)
                .isEqualTo(EmailVerification.hash(journeyId(holder), RecordingEmailCodeMailer.codeOf(mailer.last())));
        assertThat(stored.sends()).isEqualTo(2);
        assertThat(stored.attempts()).isZero();
        assertThat(stored.pendingEmail()).isEqualTo("other@example.test");
        assertThat(second.sendsLeft()).isEqualTo(1);
    }

    @Test
    @DisplayName("AC-05 — send_afterThreeCodes_isTooManyCodesWithNoWaitAndSendsNothing")
    void send_afterThreeCodes_isTooManyCodesWithNoWaitAndSendsNothing() {
        configs.put(CGCOM, config(Map.of()));
        HolderRef holder = entitledJourney();
        for (int i = 0; i < 3; i++) {
            service.send(CGCOM, holder, EMAIL, EmailLanguage.ES, CLIENT);
            clock.advance(Duration.ofSeconds(181));
        }

        assertThatThrownBy(() -> service.send(CGCOM, holder, EMAIL, EmailLanguage.ES, CLIENT))
                .isInstanceOfSatisfying(ProblemException.class, e -> {
                    assertThat(e.problem()).isEqualTo(ProblemCode.TOO_MANY_CODES);
                    assertThat(e.retryAfter()).isEmpty();
                });

        assertThat(mailer.sent()).hasSize(3);
        assertThat(clientLimit.consumed).hasValue(3);
        assertThat(trail.emailCodeRequests().getLast().result()).isEqualTo(EmailCodeOutcome.TOO_MANY_CODES);
    }

    @Test
    @DisplayName("AC-05 — send_clientAddressOverItsLimit_isTooManyRequestsWithRetryAfterAndSendsNothing")
    void send_clientAddressOverItsLimit_isTooManyRequestsWithRetryAfterAndSendsNothing() {
        configs.put(CGCOM, config(Map.of()));
        HolderRef holder = entitledJourney();
        clientLimit.deniedFor = Duration.ofMinutes(42);

        assertThatThrownBy(() -> service.send(CGCOM, holder, EMAIL, EmailLanguage.ES, CLIENT))
                .isInstanceOfSatisfying(ProblemException.class, e -> {
                    assertThat(e.problem()).isEqualTo(ProblemCode.TOO_MANY_REQUESTS);
                    assertThat(e.retryAfter()).contains(Duration.ofMinutes(42));
                });

        assertNothingSent(holder);
        assertThat(trail.emailCodeRequests()).extracting(event -> event.result())
                .containsExactly(EmailCodeOutcome.TOO_MANY_REQUESTS);
    }

    @Test
    void send_journeyLimitTrips_doesNotSpendTheClientAddressBudget() {
        configs.put(CGCOM, config(Map.of()));
        HolderRef holder = entitledJourney();
        service.send(CGCOM, holder, EMAIL, EmailLanguage.ES, CLIENT);

        assertThatThrownBy(() -> service.send(CGCOM, holder, EMAIL, EmailLanguage.ES, CLIENT))
                .isInstanceOf(ProblemException.class);

        assertThat(clientLimit.consumed).hasValue(1);
    }

    // --- AC-06, NFR-1 ---

    @Test
    @DisplayName("AC-06 — send_mailerFails_isEmailUnavailableWritesNothingAndGivesTheAddressItsSlotBack")
    void send_mailerFails_isEmailUnavailableWritesNothingAndGivesTheAddressItsSlotBack() {
        configs.put(CGCOM, config(Map.of()));
        HolderRef holder = entitledJourney();
        sessions.write(CGCOM, journeyOf(holder), Section.EMAIL, new EmailRecord("old@example.test").toJson());
        mailer.failFromNowOn();

        assertProblem(() -> service.send(CGCOM, holder, EMAIL, EmailLanguage.ES, CLIENT),
                ProblemCode.EMAIL_UNAVAILABLE);

        assertThat(sessions.read(CGCOM, journeyOf(holder), Section.EMAIL_VERIFICATION)).isEmpty();
        assertThat(sessions.read(CGCOM, journeyOf(holder), Section.EMAIL)).isPresent();
        assertThat(clientLimit.consumed).hasValue(1);
        assertThat(clientLimit.givenBack).hasValue(1);
        assertThat(trail.emailCodeRequests()).extracting(event -> event.result())
                .containsExactly(EmailCodeOutcome.EMAIL_UNAVAILABLE);
    }

    @Test
    @DisplayName("AC-06 — send_mailerFailsOnAResend_keepsThePreviousCodeAndCountsNoSend")
    void send_mailerFailsOnAResend_keepsThePreviousCodeAndCountsNoSend() {
        configs.put(CGCOM, config(Map.of()));
        HolderRef holder = entitledJourney();
        service.send(CGCOM, holder, EMAIL, EmailLanguage.ES, CLIENT);
        String firstSection = sessions.read(CGCOM, journeyOf(holder), Section.EMAIL_VERIFICATION).orElseThrow();
        clock.advance(Duration.ofSeconds(200));
        mailer.failFromNowOn();

        assertProblem(() -> service.send(CGCOM, holder, EMAIL, EmailLanguage.ES, CLIENT),
                ProblemCode.EMAIL_UNAVAILABLE);

        assertThat(sessions.read(CGCOM, journeyOf(holder), Section.EMAIL_VERIFICATION)).contains(firstSection);
        assertThat(stored(holder).sends()).isEqualTo(1);
    }

    // --- EC-06 ---

    @Test
    @DisplayName("EC-06 — send_englishWithPortalName_usesTheEnglishTemplateAndTheTenantsName")
    void send_englishWithPortalName_usesTheEnglishTemplateAndTheTenantsName() {
        configs.put(CGCOM, config(Map.of(
                "es", Map.of("portal", Map.of("app_name", "Portal DoctorID")),
                "en", Map.of("portal", Map.of("app_name", "DoctorID Portal")))));
        HolderRef holder = entitledJourney();

        service.send(CGCOM, holder, EMAIL, EmailLanguage.EN, CLIENT);

        assertThat(mailer.last().subject()).isEqualTo("Your verification code — DoctorID Portal");
        assertThat(mailer.last().body()).contains("DoctorID Portal").doesNotContain("Portal DoctorID");
    }

    @Test
    @DisplayName("EC-06 — send_spanishWithPortalName_usesTheSpanishNameOfTheTenant")
    void send_spanishWithPortalName_usesTheSpanishNameOfTheTenant() {
        configs.put(CGCOM, config(Map.of(
                "es", Map.of("portal", Map.of("app_name", "Portal DoctorID")))));
        HolderRef holder = entitledJourney();

        service.send(CGCOM, holder, EMAIL, EmailLanguage.ES, CLIENT);

        assertThat(mailer.last().subject()).isEqualTo("Tu código de verificación — Portal DoctorID");
        assertThat(mailer.last().body()).contains("Portal DoctorID");
    }

    @Test
    @DisplayName("EC-06 — send_noAppNameInTheLanguage_usesTheDefaultNameOfThatLanguage")
    void send_noAppNameInTheLanguage_usesTheDefaultNameOfThatLanguage() {
        configs.put(CGCOM, config(Map.of("es", Map.of("portal", Map.of("app_name", "Portal DoctorID")))));
        HolderRef holder = entitledJourney();

        service.send(CGCOM, holder, EMAIL, EmailLanguage.EN, CLIENT);

        assertThat(mailer.last().body()).contains("Issuance portal");
    }

    @Test
    @DisplayName("EC-06 — send_noTextsAtAll_usesTheSpanishDefaultName")
    void send_noTextsAtAll_usesTheSpanishDefaultName() {
        configs.put(CGCOM, config(Map.of()));
        HolderRef holder = entitledJourney();

        service.send(CGCOM, holder, EMAIL, EmailLanguage.ES, CLIENT);

        assertThat(mailer.last().body()).contains("Portal de emisión");
    }

    @Test
    void send_tenantWithoutConfiguration_isConfigUnavailableAndSpendsNoBudget() {
        HolderRef holder = entitledJourney();

        assertProblem(() -> service.send(CGCOM, holder, EMAIL, EmailLanguage.ES, CLIENT),
                ProblemCode.CONFIG_UNAVAILABLE);

        assertNothingSent(holder);
        assertThat(clientLimit.consumed).hasValue(0);
    }

    // --- Trail and invalid state ---

    @Test
    @DisplayName("AC-10 — send_anyOutcome_traceCarriesTheJourneyAndTheResultButNoEmailCodeOrHash")
    void send_anyOutcome_traceCarriesTheJourneyAndTheResultButNoEmailCodeOrHash() {
        configs.put(CGCOM, config(Map.of()));
        HolderRef holder = entitledJourney();

        service.send(CGCOM, holder, EMAIL, EmailLanguage.ES, CLIENT);

        assertThat(trail.emailCodeRequests()).singleElement().satisfies(event -> {
            assertThat(event.journeyId()).isEqualTo(journeyId(holder));
            assertThat(event.result()).isEqualTo(EmailCodeOutcome.SENT);
            assertThat(event.occurredAt()).isEqualTo(START);
            assertThat(event.toString()).doesNotContain(EMAIL, stored(holder).codeHash(),
                    RecordingEmailCodeMailer.codeOf(mailer.last()));
        });
    }

    @Test
    void send_trailFails_failsTheSend() {
        // Arrange
        configs.put(CGCOM, config(Map.of()));
        HolderRef holder = entitledJourney();
        trail.failFromNowOn();

        // Act & Assert
        assertThatThrownBy(() -> service.send(CGCOM, holder, EMAIL, EmailLanguage.ES, CLIENT))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void send_invalidStoredVerification_isServiceUnavailableAndSendsNothing() {
        configs.put(CGCOM, config(Map.of()));
        HolderRef holder = entitledJourney();
        sessions.write(CGCOM, journeyOf(holder), Section.EMAIL_VERIFICATION, "{\"sends\":3}");

        assertProblem(() -> service.send(CGCOM, holder, EMAIL, EmailLanguage.ES, CLIENT),
                ProblemCode.SERVICE_UNAVAILABLE);

        assertThat(mailer.sent()).isEmpty();
    }

    // --- the check: AC-02, AC-03, AC-04, AC-07, ES-02, ES-03, ES-04 ---

    private String sendCode(HolderRef holder) {
        service.send(CGCOM, holder, EMAIL, EmailLanguage.ES, CLIENT);
        return RecordingEmailCodeMailer.codeOf(mailer.last());
    }

    private String wrongCodeFor(String code) {
        return code.equals("000000") ? "000001" : "000000";
    }

    @Test
    @DisplayName("AC-02 — check_rightCode_verifiesTheEmailDropsTheCodeAndReachesTheStep")
    void check_rightCode_verifiesTheEmailDropsTheCodeAndReachesTheStep() {
        configs.put(CGCOM, config(Map.of()));
        HolderRef holder = entitledJourney();
        String code = sendCode(holder);
        clock.advance(Duration.ofSeconds(30));

        service.check(CGCOM, holder, code, CLIENT);

        assertThat(EmailRecord.fromJson(sessions.read(CGCOM, journeyOf(holder), Section.EMAIL).orElseThrow()).address())
                .isEqualTo(EMAIL);
        EmailVerificationRecord stored = stored(holder);
        assertThat(stored.codeHash()).isNull();
        assertThat(stored.codeExpiresAt()).isNull();
        assertThat(stored.sends()).isEqualTo(1);
        assertThat(stored.lastSentAt()).isEqualTo(START);
        assertThat(journeys.findById(CGCOM, journeyId(holder)).orElseThrow().step())
                .isEqualTo(JourneyStep.EMAIL_VERIFIED);
        assertThat(trail.emailCodeChecks()).extracting(event -> event.result())
                .containsExactly(JourneyAuditTrail.EmailCodeCheck.VERIFIED);
        assertThat(trail.events().getLast().kind()).isEqualTo(JourneyAuditTrail.Kind.STEP_REACHED);
        assertThat(trail.events().getLast().step()).isEqualTo(JourneyStep.EMAIL_VERIFIED);
    }

    // --- C3: the email of another person ---

    private static final String WALLET_UNIT_SERVICE = "https://cgcom.wallet.test/business-wallet/api/v1";
    private static final String PERSON_REF = "0123456789abcdef0123456789abcdef";

    private void withOnboarding() {
        configs.put(CGCOM, new PortalConfig(Map.of(), new LegalLinks(null, null, null, null),
                new Support(null, null, null, null), "https://cgcom.test/wallet",
                new ServiceSettings("doctorid.sd.1", Map.of(), new Onboarding(true, WALLET_UNIT_SERVICE), null,
                        null)));
    }

    private HolderRef journeyWithPersonRef() {
        HolderRef holder = entitledJourney();
        sessions.write(CGCOM, journeyOf(holder), Section.IDENTITY, new HolderIdentity("Elena", "Ruiz Prieto",
                new PersonalIdentifier(IdentifierType.PERSONAL_ID, "00000001R"), null, PERSON_REF).toJson());
        return holder;
    }

    private boolean emailVerified(HolderRef holder) {
        return EmailVerificationService.fromRecord(stored(holder)).isVerified()
                && sessions.read(CGCOM, journeyOf(holder), Section.EMAIL).isPresent();
    }

    @Test
    @DisplayName("C3 — check_rightCodeWithPersonRefInATenantWithOnboarding_asksTheWalletOutsideATransactionAndVerifies")
    void check_rightCodeWithPersonRefInATenantWithOnboarding_asksTheWalletOutsideATransactionAndVerifies() {
        withOnboarding();
        HolderRef holder = journeyWithPersonRef();
        String code = sendCode(holder);

        service.check(CGCOM, holder, code, CLIENT);

        assertThat(tickets.emailChecks()).singleElement().satisfies(call -> {
            assertThat(call.tenant()).isEqualTo(CGCOM);
            assertThat(call.walletUnitServiceUrl()).isEqualTo(WALLET_UNIT_SERVICE);
            assertThat(call.email()).isEqualTo(EMAIL);
            assertThat(call.personRef()).isEqualTo(PERSON_REF);
        });
        assertThat(emailCheckedInTransaction).isFalse();
        assertThat(emailVerified(holder)).isTrue();
        assertThat(journeys.findById(CGCOM, journeyId(holder)).orElseThrow().step())
                .isEqualTo(JourneyStep.EMAIL_VERIFIED);
    }

    @Test
    @DisplayName("C3 — check_emailOfAnotherPerson_isConflictTheEmailIsNotVerifiedAndTheCodeIsUsedUp")
    void check_emailOfAnotherPerson_isConflictTheEmailIsNotVerifiedAndTheCodeIsUsedUp() {
        withOnboarding();
        HolderRef holder = journeyWithPersonRef();
        String code = sendCode(holder);
        tickets.answerEmailAvailable(false);

        assertProblem(() -> service.check(CGCOM, holder, code, CLIENT), ProblemCode.EMAIL_OF_ANOTHER_PERSON);

        assertThat(emailVerified(holder)).isFalse();
        assertThat(sessions.read(CGCOM, journeyOf(holder), Section.EMAIL)).isEmpty();
        assertThat(journeys.findById(CGCOM, journeyId(holder)).orElseThrow().step())
                .isNotEqualTo(JourneyStep.EMAIL_VERIFIED);
        assertProblem(() -> service.check(CGCOM, holder, code, CLIENT), ProblemCode.TOO_MANY_ATTEMPTS);
        // The holder can write another email.
        clock.advance(Duration.ofSeconds(181));
        tickets.answerEmailAvailable(true);
        String other = sendCode(holder);
        service.check(CGCOM, holder, other, CLIENT);
        assertThat(emailVerified(holder)).isTrue();
    }

    @Test
    @DisplayName("C3 — check_wrongCode_neverAsksTheWallet")
    void check_wrongCode_neverAsksTheWallet() {
        withOnboarding();
        HolderRef holder = journeyWithPersonRef();
        String code = sendCode(holder);

        assertProblem(() -> service.check(CGCOM, holder, wrongCodeFor(code), CLIENT), ProblemCode.INVALID_CODE);

        assertThat(tickets.emailChecks()).isEmpty();
    }

    @Test
    @DisplayName("C3 — check_loginWithoutPersonRefOrTenantWithoutOnboarding_neverAsksTheWallet")
    void check_loginWithoutPersonRefOrTenantWithoutOnboarding_neverAsksTheWallet() {
        withOnboarding();
        HolderRef withoutRef = entitledJourney();
        service.check(CGCOM, withoutRef, sendCode(withoutRef), CLIENT);
        configs.put(CGCOM, config(Map.of()));
        HolderRef withoutOnboarding = journeyWithPersonRef();
        service.check(CGCOM, withoutOnboarding, sendCode(withoutOnboarding), CLIENT);

        assertThat(tickets.emailChecks()).isEmpty();
        assertThat(emailVerified(withoutRef)).isTrue();
        assertThat(emailVerified(withoutOnboarding)).isTrue();
    }

    @ParameterizedTest
    @EnumSource(value = OnboardingTicketException.Reason.class, mode = EnumSource.Mode.EXCLUDE,
            names = "EMAIL_OF_ANOTHER_PERSON")
    @DisplayName("C3 — check_walletCannotAnswer_verifiesAsBeforeAndWarnsWithoutData")
    void check_walletCannotAnswer_verifiesAsBeforeAndWarnsWithoutData(OnboardingTicketException.Reason reason,
                                                                      CapturedOutput output) {
        withOnboarding();
        HolderRef holder = journeyWithPersonRef();
        String code = sendCode(holder);
        tickets.failEmailCheckWith(reason);

        service.check(CGCOM, holder, code, CLIENT);

        assertThat(emailVerified(holder)).isTrue();
        assertThat(output.getAll()).contains("Email check of journey").doesNotContain(EMAIL, PERSON_REF);
    }

    @Test
    @DisplayName("AC-02 — check_afterItWasVerified_theCodeNoLongerServes")
    void check_afterItWasVerified_theCodeNoLongerServes() {
        configs.put(CGCOM, config(Map.of()));
        HolderRef holder = entitledJourney();
        String code = sendCode(holder);
        service.check(CGCOM, holder, code, CLIENT);

        assertProblem(() -> service.check(CGCOM, holder, code, CLIENT), ProblemCode.STEP_NOT_ALLOWED);
    }

    @Test
    @DisplayName("AC-03 — check_wrongCode_isInvalidCodeAndKeepsTheSpentAttempt")
    void check_wrongCode_isInvalidCodeAndKeepsTheSpentAttempt() {
        configs.put(CGCOM, config(Map.of()));
        HolderRef holder = entitledJourney();
        String code = sendCode(holder);

        assertProblem(() -> service.check(CGCOM, holder, wrongCodeFor(code), CLIENT), ProblemCode.INVALID_CODE);

        assertThat(stored(holder).attempts()).isEqualTo(1);
        assertThat(sessions.read(CGCOM, journeyOf(holder), Section.EMAIL)).isEmpty();
        assertThat(journeys.findById(CGCOM, journeyId(holder)).orElseThrow().step())
                .isEqualTo(JourneyStep.ENTITLEMENT_CONFIRMED);
        assertThat(trail.emailCodeChecks()).extracting(event -> event.result())
                .containsExactly(JourneyAuditTrail.EmailCodeCheck.INVALID_CODE);
    }

    @Test
    @DisplayName("AC-03 — check_fiveWrongCodes_theSixthIsTooManyAttemptsEvenWithTheRightOne")
    void check_fiveWrongCodes_theSixthIsTooManyAttemptsEvenWithTheRightOne() {
        configs.put(CGCOM, config(Map.of()));
        HolderRef holder = entitledJourney();
        String code = sendCode(holder);
        for (int i = 0; i < 5; i++) {
            assertProblem(() -> service.check(CGCOM, holder, wrongCodeFor(code), CLIENT), ProblemCode.INVALID_CODE);
        }

        assertProblem(() -> service.check(CGCOM, holder, code, CLIENT), ProblemCode.TOO_MANY_ATTEMPTS);

        assertThat(stored(holder).attempts()).isEqualTo(5);
        assertThat(sessions.read(CGCOM, journeyOf(holder), Section.EMAIL)).isEmpty();
    }

    @Test
    @DisplayName("AC-03 — check_afterTenMinutes_isExpiredCodeEvenWithTheRightOne")
    void check_afterTenMinutes_isExpiredCodeEvenWithTheRightOne() {
        configs.put(CGCOM, config(Map.of()));
        HolderRef holder = entitledJourney();
        String code = sendCode(holder);
        clock.advance(Duration.ofMinutes(10));
        // The journey stays active: the holder keeps using the page.
        journey.current(CGCOM, holder);

        assertProblem(() -> service.check(CGCOM, holder, code, CLIENT), ProblemCode.EXPIRED_CODE);

        assertThat(stored(holder).attempts()).isZero();
        assertThat(sessions.read(CGCOM, journeyOf(holder), Section.EMAIL)).isEmpty();
    }

    @Test
    @DisplayName("AC-04 — check_codeReplacedByAResend_isExpiredCodeAndTheNewOneVerifies")
    void check_codeReplacedByAResend_isExpiredCodeAndTheNewOneVerifies() {
        configs.put(CGCOM, config(Map.of()));
        HolderRef holder = entitledJourney();
        String first = sendCode(holder);
        clock.advance(Duration.ofSeconds(181));
        String second = sendCode(holder);

        if (!first.equals(second)) {
            assertProblem(() -> service.check(CGCOM, holder, first, CLIENT), ProblemCode.EXPIRED_CODE);
        }
        service.check(CGCOM, holder, second, CLIENT);

        assertThat(sessions.read(CGCOM, journeyOf(holder), Section.EMAIL)).isPresent();
    }

    @Test
    @DisplayName("AC-07 — check_newCodeToAnotherEmail_verifiesTheNewEmailAndItIsTheOneKept")
    void check_newCodeToAnotherEmail_verifiesTheNewEmailAndItIsTheOneKept() {
        configs.put(CGCOM, config(Map.of()));
        HolderRef holder = entitledJourney();
        service.check(CGCOM, holder, sendCode(holder), CLIENT);
        clock.advance(Duration.ofSeconds(181));
        service.send(CGCOM, holder, "new.address@example.test", EmailLanguage.ES, CLIENT);
        assertThat(sessions.read(CGCOM, journeyOf(holder), Section.EMAIL)).isEmpty();

        service.check(CGCOM, holder, RecordingEmailCodeMailer.codeOf(mailer.last()), CLIENT);

        assertThat(EmailRecord.fromJson(sessions.read(CGCOM, journeyOf(holder), Section.EMAIL).orElseThrow()).address())
                .isEqualTo("new.address@example.test");
        // The step only goes forward: it was email_verified before and stays so.
        assertThat(journeys.findById(CGCOM, journeyId(holder)).orElseThrow().step())
                .isEqualTo(JourneyStep.EMAIL_VERIFIED);
    }

    @Test
    @DisplayName("AC-07 — check_afterANewCodeWasSent_theStepNeverGoesBack")
    void check_afterANewCodeWasSent_theStepNeverGoesBack() {
        configs.put(CGCOM, config(Map.of()));
        HolderRef holder = entitledJourney();
        service.check(CGCOM, holder, sendCode(holder), CLIENT);
        clock.advance(Duration.ofSeconds(181));

        service.send(CGCOM, holder, "new.address@example.test", EmailLanguage.ES, CLIENT);

        assertThat(journeys.findById(CGCOM, journeyId(holder)).orElseThrow().step())
                .isEqualTo(JourneyStep.EMAIL_VERIFIED);
        assertThat(sessions.read(CGCOM, journeyOf(holder), Section.EMAIL)).isEmpty();
    }

    @Test
    @DisplayName("ES-03 — check_neverSent_isStepNotAllowed")
    void check_neverSent_isStepNotAllowed() {
        configs.put(CGCOM, config(Map.of()));
        HolderRef holder = entitledJourney();

        assertProblem(() -> service.check(CGCOM, holder, "123456", CLIENT), ProblemCode.STEP_NOT_ALLOWED);

        assertThat(trail.emailCodeChecks()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "12345", "1234567", "12345a", " 123456", "abcdef"})
    @DisplayName("ES-02 — check_malformedCode_isBadRequestAndSpendsNoAttempt")
    void check_malformedCode_isBadRequestAndSpendsNoAttempt(String code) {
        configs.put(CGCOM, config(Map.of()));
        HolderRef holder = entitledJourney();
        sendCode(holder);

        assertProblem(() -> service.check(CGCOM, holder, code, CLIENT), ProblemCode.BAD_REQUEST);
        assertProblem(() -> service.check(CGCOM, holder, null, CLIENT), ProblemCode.BAD_REQUEST);

        assertThat(stored(holder).attempts()).isZero();
        assertThat(trail.emailCodeChecks()).isEmpty();
    }

    @Test
    @DisplayName("ES-04 — check_withdrawnJourney_isClosed")
    void check_withdrawnJourney_isClosed() {
        configs.put(CGCOM, config(Map.of()));
        HolderRef holder = entitledJourney();
        sendCode(holder);
        journey.cancel(CGCOM, holder);

        assertThatThrownBy(() -> service.check(CGCOM, holder, "123456", CLIENT)).isInstanceOf(JourneyClosedException.class);
    }

    @Test
    @DisplayName("ES-04 — check_offerAlreadyDelivered_isStepNotAllowed")
    void check_offerAlreadyDelivered_isStepNotAllowed() {
        configs.put(CGCOM, config(Map.of()));
        HolderRef holder = entitledJourney();
        String code = sendCode(holder);
        Journey completed = journeys.findById(CGCOM, journeyId(holder)).orElseThrow();
        completed.complete(clock.instant());
        journeys.update(CGCOM, completed, JourneyState.IN_PROGRESS);

        assertProblem(() -> service.check(CGCOM, holder, code, CLIENT), ProblemCode.STEP_NOT_ALLOWED);
    }

    @Test
    @DisplayName("AC-10 — check_anyOutcome_traceCarriesNeitherEmailNorCodeNorHash")
    void check_anyOutcome_traceCarriesNeitherEmailNorCodeNorHash() {
        configs.put(CGCOM, config(Map.of()));
        HolderRef holder = entitledJourney();
        String code = sendCode(holder);
        String hash = stored(holder).codeHash();
        assertProblem(() -> service.check(CGCOM, holder, wrongCodeFor(code), CLIENT), ProblemCode.INVALID_CODE);
        service.check(CGCOM, holder, code, CLIENT);

        assertThat(trail.emailCodeChecks()).hasSize(2).allSatisfy(event ->
                assertThat(event.toString()).doesNotContain(EMAIL, code, hash));
        assertThat(trail.events()).allSatisfy(event -> assertThat(event.toString()).doesNotContain(EMAIL, code, hash));
    }

    @Test
    void check_trailFails_failsTheCheck() {
        // Arrange
        configs.put(CGCOM, config(Map.of()));
        HolderRef holder = entitledJourney();
        String code = sendCode(holder);
        trail.failFromNowOn();

        // Act & Assert
        assertThatThrownBy(() -> service.check(CGCOM, holder, code, CLIENT)).isInstanceOf(IllegalStateException.class);
    }

    // --- EUD-375: limits of the checks (AC-02, AC-03, AC-06, EC-01 to EC-05, ES-01, ES-02) ---

    @Test
    @DisplayName("AC-02 — check_clientAddressOverItsLimit_isTooManyRequestsBeforeLookingAtAnything")
    void check_clientAddressOverItsLimit_isTooManyRequestsBeforeLookingAtAnything() {
        configs.put(CGCOM, config(Map.of()));
        HolderRef holder = entitledJourney();
        String code = sendCode(holder);
        checkLimit.deniedFor = Duration.ofMinutes(42);

        assertThatThrownBy(() -> service.check(CGCOM, holder, code, CLIENT))
                .isInstanceOfSatisfying(ProblemException.class, e -> {
                    assertThat(e.problem()).isEqualTo(ProblemCode.TOO_MANY_REQUESTS);
                    assertThat(e.retryAfter()).contains(Duration.ofMinutes(42));
                });

        assertThat(stored(holder).attempts()).isZero();
        assertThat(stored(holder).checks()).isEmpty();
        assertThat(sessions.read(CGCOM, journeyOf(holder), Section.EMAIL)).isEmpty();
        // AC-06: refused before the journey is read, so the event carries no journey but the tenant of the request.
        assertThat(trail.emailCodeChecks()).extracting(event -> event.result(), event -> event.journeyId())
                .containsExactly(org.assertj.core.groups.Tuple.tuple(
                        JourneyAuditTrail.EmailCodeCheck.TOO_MANY_REQUESTS, null));
        assertThat(trail.emailCodeCheckTenants()).containsExactly(CGCOM);
    }

    @Test
    @DisplayName("EC-03 — check_malformedCodeOverTheClientLimit_isTooManyRequestsNotBadRequest")
    void check_malformedCodeOverTheClientLimit_isTooManyRequestsNotBadRequest() {
        configs.put(CGCOM, config(Map.of()));
        HolderRef holder = entitledJourney();
        sendCode(holder);
        checkLimit.deniedFor = Duration.ofSeconds(5);

        assertProblem(() -> service.check(CGCOM, holder, "12ab", CLIENT), ProblemCode.TOO_MANY_REQUESTS);
    }

    @Test
    @DisplayName("EC-03 — check_malformedCodeWithinTheClientLimit_isBadRequestCountsForTheClientNotTheJourney")
    void check_malformedCodeWithinTheClientLimit_isBadRequestCountsForTheClientNotTheJourney() {
        configs.put(CGCOM, config(Map.of()));
        HolderRef holder = entitledJourney();
        sendCode(holder);

        assertProblem(() -> service.check(CGCOM, holder, "12ab", CLIENT), ProblemCode.BAD_REQUEST);

        assertThat(checkLimit.consumed).hasValue(1);
        assertThat(stored(holder).checks()).isEmpty();
        assertThat(stored(holder).attempts()).isZero();
    }

    @Test
    @DisplayName("ES-01 — check_noCodePending_isStepNotAllowedAndCountsForTheClientAddress")
    void check_noCodePending_isStepNotAllowedAndCountsForTheClientAddress() {
        configs.put(CGCOM, config(Map.of()));
        HolderRef holder = entitledJourney();

        assertProblem(() -> service.check(CGCOM, holder, "123456", CLIENT), ProblemCode.STEP_NOT_ALLOWED);

        assertThat(checkLimit.consumed).hasValue(1);
    }

    @Test
    @DisplayName("AC-03 — check_eleventhCheckOfTheJourney_isTooManyRequestsWithoutComparingNorSpendingAttempts")
    void check_eleventhCheckOfTheJourney_isTooManyRequestsWithoutComparingNorSpendingAttempts() {
        configs.put(CGCOM, config(Map.of()));
        HolderRef holder = entitledJourney();
        String code = sendCode(holder);
        writeChecks(holder, START.minusSeconds(600), 10);

        assertThatThrownBy(() -> service.check(CGCOM, holder, code, CLIENT))
                .isInstanceOfSatisfying(ProblemException.class, e -> {
                    assertThat(e.problem()).isEqualTo(ProblemCode.TOO_MANY_REQUESTS);
                    // The oldest check, 10 minutes ago, leaves the hour in 50 minutes.
                    assertThat(e.retryAfter()).contains(Duration.ofMinutes(50));
                });

        assertThat(stored(holder).attempts()).isZero();
        assertThat(stored(holder).checks()).hasSize(10);
        assertThat(sessions.read(CGCOM, journeyOf(holder), Section.EMAIL)).isEmpty();
        assertThat(trail.emailCodeChecks()).extracting(event -> event.result(), event -> event.journeyId())
                .containsExactly(org.assertj.core.groups.Tuple.tuple(
                        JourneyAuditTrail.EmailCodeCheck.TOO_MANY_REQUESTS, journeyId(holder)));
    }

    @Test
    @DisplayName("EC-01 — check_limitedWithFourAttemptsSpent_theRightCodeVerifiesOnceTheLimitIsOver")
    void check_limitedWithFourAttemptsSpent_theRightCodeVerifiesOnceTheLimitIsOver() {
        configs.put(CGCOM, config(Map.of()));
        HolderRef holder = entitledJourney();
        String code = sendCode(holder);
        for (int i = 0; i < 4; i++) {
            assertProblem(() -> service.check(CGCOM, holder, wrongCodeFor(code), CLIENT), ProblemCode.INVALID_CODE);
        }
        writeChecks(holder, START, 10);

        assertProblem(() -> service.check(CGCOM, holder, code, CLIENT), ProblemCode.TOO_MANY_REQUESTS);
        assertThat(stored(holder).attempts()).isEqualTo(4);

        // Once the window has slid past those checks, the right code still has its last attempt (EC-05).
        writeChecks(holder, START.minus(Duration.ofHours(1)).minusSeconds(30), 10);
        service.check(CGCOM, holder, code, CLIENT);

        assertThat(sessions.read(CGCOM, journeyOf(holder), Section.EMAIL)).isPresent();
    }

    @Test
    @DisplayName("EC-02 — check_exhaustedOrExpiredCode_stillCountsAndTheCountIsKeptWhenTheAnswerIsAnError")
    void check_exhaustedOrExpiredCode_stillCountsAndTheCountIsKeptWhenTheAnswerIsAnError() {
        configs.put(CGCOM, config(Map.of()));
        HolderRef holder = entitledJourney();
        String code = sendCode(holder);
        for (int i = 0; i < 5; i++) {
            assertProblem(() -> service.check(CGCOM, holder, wrongCodeFor(code), CLIENT), ProblemCode.INVALID_CODE);
        }

        assertProblem(() -> service.check(CGCOM, holder, code, CLIENT), ProblemCode.TOO_MANY_ATTEMPTS);
        assertThat(stored(holder).checks()).hasSize(6);


        HolderRef other = entitledJourney();
        String otherCode = sendCode(other);
        clock.advance(Duration.ofMinutes(11));
        assertProblem(() -> service.check(CGCOM, other, otherCode, CLIENT), ProblemCode.EXPIRED_CODE);
        assertThat(stored(other).checks()).hasSize(1);
    }

    @Test
    @DisplayName("EC-02 — check_exhaustedCodeAtTheEleventhCheck_isTooManyRequestsNotTooManyAttempts")
    void check_exhaustedCodeAtTheEleventhCheck_isTooManyRequestsNotTooManyAttempts() {
        configs.put(CGCOM, config(Map.of()));
        HolderRef holder = entitledJourney();
        String code = sendCode(holder);
        for (int i = 0; i < 5; i++) {
            assertProblem(() -> service.check(CGCOM, holder, wrongCodeFor(code), CLIENT), ProblemCode.INVALID_CODE);
        }
        for (int i = 0; i < 5; i++) {
            assertProblem(() -> service.check(CGCOM, holder, code, CLIENT), ProblemCode.TOO_MANY_ATTEMPTS);
        }

        assertProblem(() -> service.check(CGCOM, holder, code, CLIENT), ProblemCode.TOO_MANY_REQUESTS);
    }

    @Test
    @DisplayName("EC-04 — send_newCode_keepsTheCountOfChecksOfTheJourney")
    void send_newCode_keepsTheCountOfChecksOfTheJourney() {
        configs.put(CGCOM, config(Map.of()));
        HolderRef holder = entitledJourney();
        String code = sendCode(holder);
        assertProblem(() -> service.check(CGCOM, holder, wrongCodeFor(code), CLIENT), ProblemCode.INVALID_CODE);
        clock.advance(Duration.ofSeconds(181));

        service.send(CGCOM, holder, EMAIL, EmailLanguage.ES, CLIENT);

        assertThat(stored(holder).checks()).containsExactly(START);
        assertThat(stored(holder).attempts()).isZero();
    }

    @Test
    @DisplayName("ES-02 — check_trailFailsOnALimitedCheck_stillAnswersTooManyRequests")
    void check_trailFailsOnALimitedCheck_stillAnswersTooManyRequests(CapturedOutput output) {
        configs.put(CGCOM, config(Map.of()));
        HolderRef holder = entitledJourney();
        String code = sendCode(holder);
        checkLimit.deniedFor = Duration.ofSeconds(30);
        trail.failFromNowOn();

        assertThatThrownBy(() -> service.check(CGCOM, holder, code, CLIENT))
                .isInstanceOfSatisfying(ProblemException.class, e -> {
                    assertThat(e.problem()).isEqualTo(ProblemCode.TOO_MANY_REQUESTS);
                    assertThat(e.retryAfter()).contains(Duration.ofSeconds(30));
                });

        assertThat(output.getOut()).contains("Could not record the email code check of journey")
                .doesNotContain(EMAIL, code);
    }

    @Test
    @DisplayName("ES-02 — check_trailFailsOnACheckLimitedOnTheJourney_stillAnswersTooManyRequests")
    void check_trailFailsOnACheckLimitedOnTheJourney_stillAnswersTooManyRequests(CapturedOutput output) {
        configs.put(CGCOM, config(Map.of()));
        HolderRef holder = entitledJourney();
        String code = sendCode(holder);
        writeChecks(holder, START.minusSeconds(600), 10);
        trail.failFromNowOn();

        assertThatThrownBy(() -> service.check(CGCOM, holder, code, CLIENT))
                .isInstanceOfSatisfying(ProblemException.class, e -> {
                    assertThat(e.problem()).isEqualTo(ProblemCode.TOO_MANY_REQUESTS);
                    assertThat(e.retryAfter()).contains(Duration.ofMinutes(50));
                });

        assertThat(output.getOut()).contains("Could not record the email code check of journey " + journeyId(holder))
                .doesNotContain(EMAIL, code);
    }

    @Test
    @DisplayName("AC-02 — check_limitedOnTheJourney_leavesTheClientBudgetSpentNotGivenBack")
    void check_limitedOnTheJourney_leavesTheClientBudgetSpentNotGivenBack() {
        configs.put(CGCOM, config(Map.of()));
        HolderRef holder = entitledJourney();
        String code = sendCode(holder);
        writeChecks(holder, START, 10);

        assertProblem(() -> service.check(CGCOM, holder, code, CLIENT), ProblemCode.TOO_MANY_REQUESTS);

        assertThat(checkLimit.consumed).hasValue(1);
        assertThat(clientLimit.consumed).hasValue(1);
    }

    // --- helpers ---

    /** Rewrites the stored section as if the journey had made {@code count} checks, one a second from {@code from}. */
    private void writeChecks(HolderRef holder, Instant from, int count) {
        EmailVerificationRecord section = stored(holder);
        List<Instant> checks = new java.util.ArrayList<>();
        for (int i = 0; i < count; i++) {
            checks.add(from.plusSeconds(i));
        }
        sessions.write(CGCOM, journeyOf(holder), Section.EMAIL_VERIFICATION, new EmailVerificationRecord(
                section.pendingEmail(), section.codeHash(), section.codeExpiresAt(), section.attempts(),
                section.sends(), section.lastSentAt(), section.voidedCodeHashes(), checks).toJson());
    }

    private void assertNothingSent(HolderRef holder) {
        assertThat(mailer.sent()).isEmpty();
        assertThat(sessions.read(CGCOM, journeyOf(holder), Section.EMAIL_VERIFICATION)).isEmpty();
    }

    private static void assertProblem(org.assertj.core.api.ThrowableAssert.ThrowingCallable call, ProblemCode code) {
        assertThatThrownBy(call).isInstanceOfSatisfying(ProblemException.class,
                e -> assertThat(e.problem()).isEqualTo(code));
    }

    private EmailVerificationRecord stored(HolderRef holder) {
        return EmailVerificationRecord.fromJson(
                sessions.read(CGCOM, journeyOf(holder), Section.EMAIL_VERIFICATION).orElseThrow());
    }

    private UUID journeyId(HolderRef holder) {
        return sessions.journeyOf(CGCOM, holder).orElseThrow();
    }

    private HolderRef identifiedJourney() {
        HolderRef holder = startJourney(CGCOM);
        sessions.write(CGCOM, journeyOf(holder), Section.IDENTITY, new HolderIdentity("Elena", "Ruiz Prieto",
                new PersonalIdentifier(IdentifierType.PERSONAL_ID, "00000001R"), "elena.token@example.test").toJson());
        journey.reach(CGCOM, holder, JourneyProgress.Step.IDENTIFIED);
        return holder;
    }

    private HolderRef entitledJourney() {
        HolderRef holder = identifiedJourney();
        sessions.write(CGCOM, journeyOf(holder), Section.ENTITLEMENT, EntitlementRecords.available(IdentifierType.PERSONAL_ID,
                Map.of("legally_entitled", true),
                new EntitlementRecord.Preview("DoctorID", List.of()), null, clock.instant()).toJson());
        journey.reach(CGCOM, holder, JourneyProgress.Step.ENTITLEMENT_CONFIRMED);
        return holder;
    }

    private static PortalConfig config(Map<String, Object> texts) {
        return new PortalConfig(texts, new LegalLinks(null, null, null, null),
                new Support(null, null, null, null), "https://cgcom.test/wallet", null);
    }

    private UUID journeyOf(HolderRef holder) {
        return sessions.journeyOf(CGCOM, holder).orElseThrow();
    }

    /** A journey opened for a new holder, as {@code POST /journey} opens it, with a default identity. */
    private HolderRef startJourney(TenantId tenant) {
        HolderRef holder = Holders.next();
        journey.open(tenant, holder, new HolderIdentity("Lucia", "Prueba Sintetica",
                new PersonalIdentifier(IdentifierType.PERSONAL_ID, "00000001R"), null), null);
        return holder;
    }
}
