package es.in2.issuanceportal.shared.audit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

/** Runs without the audit sources on the classpath, as the build without the audit starter does. */
class MissingAuditAdapterGuardTest {

    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withUserConfiguration(MissingAuditAdapterGuard.class);

    @Nested
    @DisplayName("AC-11 — a build without the audit adapter")
    class WithoutTheAdapter {

        @Test
        void start_publisherOn_failsSayingTheBuildHasNoAdapter() {
            // Arrange
            ApplicationContextRunner switchedOn = context.withPropertyValues("auditoria.publisher.enabled=true");

            // Act & Assert
            switchedOn.run(started -> assertThat(started).getFailure()
                    .hasMessageContaining("does not include the audit adapter")
                    .hasMessageContaining("-PenableAudit=true"));
        }

        @Test
        void start_publisherOff_succeeds() {
            // Arrange
            ApplicationContextRunner switchedOff = context.withPropertyValues("auditoria.publisher.enabled=false");

            // Act & Assert
            switchedOff.run(started -> assertThat(started).hasNotFailed()
                    .doesNotHaveBean(MissingAuditAdapterGuard.class));
        }
    }
}
