package es.in2.issuanceportal.shared.audit;

import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.stereotype.Component;

/**
 * Runs only with the audit publisher off, when the trails record nothing: it stops the start where auditing is
 * required, and otherwise says in the log that nothing is audited.
 */
@Slf4j
@Component
@ConditionalOnBooleanProperty(name = "auditoria.publisher.enabled", havingValue = false, matchIfMissing = true)
class UnauditedStartCheck {

    UnauditedStartCheck(AuditRequirementProperties audit) {
        if (audit.required()) {
            throw new IllegalStateException("auditoria.required (AUDIT_REQUIRED) is true but the audit publisher "
                    + "is off (AUDIT_PUBLISHER_ENABLED): nothing would be audited");
        }
        log.warn("The audit publisher is off: the portal records no audit trail");
    }
}
