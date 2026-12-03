package es.in2.issuanceportal.shared.audit;

import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingClass;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Stops the start of a build without the audit adapters that is asked to audit, with a message that says why. The
 * adapter is named as text: this class is also compiled without it. It acts before any bean is created, so the
 * missing audit trails are not what the log reports.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnBooleanProperty("auditoria.publisher.enabled")
@ConditionalOnMissingClass("es.in2.issuanceportal.shared.audit.AuditOutbox")
class MissingAuditAdapterGuard {

    private MissingAuditAdapterGuard() {
    }

    @Bean
    static BeanFactoryPostProcessor missingAuditAdapter() {
        return beanFactory -> {
            throw new IllegalStateException("auditoria.publisher.enabled (AUDIT_PUBLISHER_ENABLED) is true but this "
                    + "build does not include the audit adapter: build it with -PenableAudit=true");
        };
    }
}
