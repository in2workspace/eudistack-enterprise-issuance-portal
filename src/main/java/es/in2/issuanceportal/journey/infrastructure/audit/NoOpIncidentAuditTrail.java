package es.in2.issuanceportal.journey.infrastructure.audit;

import es.in2.issuanceportal.journey.application.port.IncidentAuditTrail;
import es.in2.issuanceportal.shared.tenant.TenantId;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.stereotype.Component;

/**
 * Records nothing: the trail of the incidents with the audit publisher off, which is also the only one in a build
 * without the audit starter.
 */
@Component
@ConditionalOnBooleanProperty(name = "auditoria.publisher.enabled", havingValue = false, matchIfMissing = true)
class NoOpIncidentAuditTrail implements IncidentAuditTrail {

    @Override
    public void append(TenantId tenant, Event event) {
        // Audit is off: nothing is recorded.
    }
}
