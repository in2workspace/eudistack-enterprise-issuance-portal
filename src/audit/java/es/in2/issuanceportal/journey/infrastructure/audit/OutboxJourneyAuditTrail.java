package es.in2.issuanceportal.journey.infrastructure.audit;

import com.eudistack.auditoria.domain.AuditDraft;
import com.eudistack.auditoria.domain.AuditFact;
import es.in2.issuanceportal.journey.application.port.JourneyAuditTrail;
import es.in2.issuanceportal.journey.domain.WithdrawalReason;
import es.in2.issuanceportal.shared.audit.AuditOutbox;
import es.in2.issuanceportal.shared.tenant.TenantId;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

import java.util.UUID;

import static es.in2.issuanceportal.shared.audit.AuditOutbox.journeyFact;

/**
 * The trail of a journey as events of the audit catalogue (category {@code issuance_portal}), only with the audit
 * publisher on. A failure to stage reaches the caller, which decides whether it undoes its change.
 */
@Component
@Primary // Never registered along with the no-op trail; said for whoever cannot tell from the conditions.
@ConditionalOnBooleanProperty("auditoria.publisher.enabled")
@RequiredArgsConstructor
class OutboxJourneyAuditTrail implements JourneyAuditTrail {

    private static final String STEP = "step";
    private static final String STATE = "state";
    private static final String REQUEST_ID = "request_id";
    private static final String PROCESS_ID = "issuance_process_id";
    private static final String HAS_PROCESS = "has_process";
    private static final String REJECTED = "Rejected";
    private static final String UNAVAILABLE = "Unavailable";

    private final AuditOutbox outbox;

    /** An expiry is the portal's own doing, also when it is found while serving the holder. */
    @Override
    public void append(TenantId tenant, Event event) {
        AuditDraft draft = AuditDraft.success(factOf(tenant, event));
        boolean expiry = event.endCause().filter(cause -> cause == EndCause.EXPIRED).isPresent()
                || event.withdrawalReason().filter(reason -> reason == WithdrawalReason.EXPIRED).isPresent();
        if (expiry) {
            outbox.stageAsSystem(tenant, event.journeyId(), draft);
        } else {
            outbox.stage(event.journeyId(), draft);
        }
    }

    private static AuditFact factOf(TenantId tenant, Event event) {
        return switch (event.kind()) {
            case STARTED -> progress(tenant, "JourneyStarted", "StartJourney", event)
                    .detail("identification_method", event.identificationMethod().orElseThrow(
                            () -> new IllegalStateException("JourneyStarted needs the identification method of the journey: "
                                    + "the audit catalogue requires it")))
                    .build();
            case STEP_REACHED -> progress(tenant, "JourneyStepReached", "ReachStep", event).build();
            case COMPLETED -> progress(tenant, "JourneyCompleted", "CompleteJourney", event).build();
            case WITHDRAWN -> progress(tenant, "JourneyWithdrawn", "WithdrawJourney", event)
                    .detail("withdrawal_reason", event.withdrawalReason().map(WithdrawalReason::code).orElse(null))
                    .build();
            case ENDED -> journeyFact(tenant, "JourneyEnded", "EndJourney", event.journeyId())
                    .detail("end_cause", event.endCause().map(EndCause::code).orElse(null))
                    .build();
        };
    }

    private static AuditFact.Builder progress(TenantId tenant, String eventType, String action, Event event) {
        return journeyFact(tenant, eventType, action, event.journeyId())
                .detail(STEP, event.step().code())
                .detail(STATE, event.state().code());
    }

    /** Only an accepted confirmation says whether the request had its process. */
    @Override
    public void append(TenantId tenant, RequestConfirmed event) {
        AuditFact.Builder fact = journeyFact(tenant, "IssuanceRequestConfirmed", "ConfirmIssuanceRequest",
                event.journeyId()).detail(REQUEST_ID, event.requestId());
        outbox.stage(event.journeyId(), switch (event.result()) {
            case ACCEPTED -> AuditDraft.success(fact.detail(HAS_PROCESS, false).build());
            case ACCEPTED_WITH_PROCESS -> AuditDraft.success(fact.detail(HAS_PROCESS, true).build());
            case EMAIL_NOT_VERIFIED -> AuditDraft.denied(fact.build(), "EmailNotVerified");
            case REQUEST_NOT_AVAILABLE -> AuditDraft.denied(fact.build(), "RequestNotAvailable");
            case JOURNEY_CLOSED -> AuditDraft.denied(fact.build(), "JourneyClosed");
        });
    }

    @Override
    public void append(TenantId tenant, IssuanceRequested event) {
        AuditFact fact = journeyFact(tenant, "PortalIssuanceRequested", "RequestIssuance", event.journeyId())
                .detail(REQUEST_ID, event.requestId())
                .detail(PROCESS_ID, event.issuanceProcessId().orElse(null))
                .build();
        outbox.stage(event.journeyId(), switch (event.result()) {
            case ISSUED -> AuditDraft.success(fact);
            case REJECTED -> AuditDraft.denied(fact, REJECTED);
            case UNAVAILABLE -> AuditDraft.failure(fact, UNAVAILABLE);
            case SYSTEM_TOKEN_UNAVAILABLE -> AuditDraft.failure(fact, "SystemTokenUnavailable");
            case ONBOARDING_FAILED -> AuditDraft.failure(fact, "OnboardingFailed");
        });
    }

    @Override
    public void append(TenantId tenant, OfferRenewalRequested event) {
        AuditFact fact = journeyFact(tenant, "OfferRenewalRequested", "RenewOffer", event.journeyId())
                .detail(REQUEST_ID, event.requestId())
                .detail(PROCESS_ID, event.issuanceProcessId())
                .build();
        outbox.stage(event.journeyId(), switch (event.result()) {
            case RENEWED -> AuditDraft.success(fact);
            case REQUEST_SAVED -> AuditDraft.denied(fact, "RequestSaved");
            case REJECTED -> AuditDraft.denied(fact, REJECTED);
            case UNAVAILABLE -> AuditDraft.failure(fact, UNAVAILABLE);
        });
    }

    @Override
    public void append(TenantId tenant, RequestSaved event) {
        outbox.stage(event.journeyId(), AuditDraft.success(
                journeyFact(tenant, "IssuanceRequestSaved", "SaveRequest", event.journeyId())
                        .detail(REQUEST_ID, event.requestId())
                        .detail(PROCESS_ID, event.issuanceProcessId())
                        .detail("origin", event.origin().code())
                        .build()));
    }

    @Override
    public void append(TenantId tenant, OnboardingTicketRequested event) {
        AuditFact fact = journeyFact(tenant, "OnboardingTicketRequested", "RequestOnboardingTicket", event.journeyId())
                .build();
        outbox.stage(event.journeyId(), switch (event.result()) {
            case CREATED -> AuditDraft.success(fact);
            case FAILED -> AuditDraft.failure(fact, "NotCreated");
        });
    }

    @Override
    public void append(TenantId tenant, EmailCodeRequested event) {
        AuditFact fact = journeyFact(tenant, "EmailVerificationCodeRequested", "SendVerificationCode", event.journeyId())
                .build();
        outbox.stage(event.journeyId(), switch (event.result()) {
            case SENT -> AuditDraft.success(fact);
            case RESEND_TOO_SOON -> AuditDraft.denied(fact, "ResendTooSoon");
            case TOO_MANY_CODES -> AuditDraft.denied(fact, "TooManyCodes");
            case TOO_MANY_REQUESTS -> AuditDraft.denied(fact, "TooManyRequests");
            case EMAIL_UNAVAILABLE -> AuditDraft.failure(fact, "EmailUnavailable");
        });
    }

    /** The limit per client address refuses a check before its journey is looked at: it has its own resource. */
    @Override
    public void append(TenantId tenant, EmailCodeChecked event) {
        String eventType = "EmailVerificationCodeChecked";
        String action = "CheckVerificationCode";
        UUID journeyId = event.journeyId();
        AuditFact fact = journeyId == null
                ? AuditFact.builder(eventType).action(action).resource("email-verification:" + event.eventId())
                        .tenant(tenant.value()).build()
                : journeyFact(tenant, eventType, action, journeyId).build();
        AuditDraft draft = switch (event.result()) {
            case VERIFIED -> AuditDraft.success(fact);
            case INVALID_CODE -> AuditDraft.denied(fact, "InvalidCode");
            case EXPIRED_CODE -> AuditDraft.denied(fact, "ExpiredCode");
            case TOO_MANY_ATTEMPTS -> AuditDraft.denied(fact, "TooManyAttempts");
            case TOO_MANY_REQUESTS -> AuditDraft.denied(fact, "TooManyRequests");
        };
        if (journeyId == null) {
            outbox.stage(draft);
        } else {
            outbox.stage(journeyId, draft);
        }
    }
}
