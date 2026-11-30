package es.in2.issuanceportal.authenticsource.infrastructure.audit;

import es.in2.issuanceportal.authenticsource.application.port.AuthenticSourceAuditTrail;
import es.in2.issuanceportal.shared.tenant.TenantId;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.stereotype.Component;

/**
 * Records nothing: the trail of the checks and notices with the audit publisher off, which is also the only one
 * in a build without the audit starter.
 */
@Component
@ConditionalOnBooleanProperty(name = "auditoria.publisher.enabled", havingValue = false, matchIfMissing = true)
class NoOpAuthenticSourceAuditTrail implements AuthenticSourceAuditTrail {

    @Override
    public void append(TenantId tenant, Event event) {
        // Audit is off: nothing is recorded.
    }

    @Override
    public void appendDispute(TenantId tenant, DisputeEvent event) {
        // Audit is off: nothing is recorded.
    }
}
