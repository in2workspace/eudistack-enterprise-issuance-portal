package es.in2.issuanceportal.shared.audit;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Whether this deployment may run without auditing. Read also in a build without the audit starter, which has no
 * properties of its own for it.
 *
 * @param required {@code true}: the service does not start with the audit publisher off
 */
@ConfigurationProperties("auditoria")
public record AuditRequirementProperties(@DefaultValue("false") boolean required) {
}
