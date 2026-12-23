package es.in2.issuanceportal.journey.infrastructure.audit;

import es.in2.issuanceportal.journey.application.port.JourneyAuditTrail;
import es.in2.issuanceportal.shared.tenant.TenantId;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.stereotype.Component;

/**
 * Records nothing: the trail of a journey with the audit publisher off, which is also the only one in a build
 * without the audit starter.
 */
@Component
@ConditionalOnBooleanProperty(name = "auditoria.publisher.enabled", havingValue = false, matchIfMissing = true)
class NoOpJourneyAuditTrail implements JourneyAuditTrail {

    @Override
    public void append(TenantId tenant, Event event) {
        // Audit is off: nothing is recorded.
    }

    @Override
    public void append(TenantId tenant, RequestConfirmed event) {
        // Audit is off: nothing is recorded.
    }

    @Override
    public void append(TenantId tenant, RequestSaved event) {
        // Audit is off: nothing is recorded.
    }

    @Override
    public void append(TenantId tenant, OfferRenewalRequested event) {
        // Audit is off: nothing is recorded.
    }

    @Override
    public void append(TenantId tenant, IssuanceRequested event) {
        // Audit is off: nothing is recorded.
    }

    @Override
    public void append(TenantId tenant, OnboardingTicketRequested event) {
        // Audit is off: nothing is recorded.
    }

    @Override
    public void append(TenantId tenant, EmailCodeRequested event) {
        // Audit is off: nothing is recorded.
    }

    @Override
    public void append(TenantId tenant, EmailCodeChecked event) {
        // Audit is off: nothing is recorded.
    }
}
