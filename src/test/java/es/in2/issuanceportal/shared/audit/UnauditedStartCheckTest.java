package es.in2.issuanceportal.shared.audit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

import static org.assertj.core.api.Assertions.assertThat;

@ExtendWith(OutputCaptureExtension.class)
class UnauditedStartCheckTest {

    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withUserConfiguration(Check.class);

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(AuditRequirementProperties.class)
    @Import(UnauditedStartCheck.class)
    static class Check {
    }

    @Nested
    @DisplayName("AC-11 — auditoria.required")
    class Required {

        @Test
        void start_defaultSettings_succeedsAndWarnsThatNothingIsAudited(CapturedOutput output) {
            // Arrange
            ApplicationContextRunner defaults = context;

            // Act & Assert
            defaults.run(started -> assertThat(started).hasNotFailed().hasSingleBean(UnauditedStartCheck.class));
            assertThat(output.getAll()).contains("the portal records no audit trail");
        }

        @Test
        void start_requiredWithThePublisherOff_failsNamingBothVariables() {
            // Arrange
            ApplicationContextRunner required = context.withPropertyValues("auditoria.required=true");

            // Act & Assert
            required.run(started -> assertThat(started).getFailure().rootCause()
                    .hasMessageContaining("AUDIT_REQUIRED")
                    .hasMessageContaining("AUDIT_PUBLISHER_ENABLED"));
        }

        @Test
        void start_requiredWithThePublisherOn_succeeds() {
            // Arrange
            ApplicationContextRunner auditing = context.withPropertyValues("auditoria.required=true",
                    "auditoria.publisher.enabled=true");

            // Act & Assert
            auditing.run(started -> assertThat(started).hasNotFailed().doesNotHaveBean(UnauditedStartCheck.class));
        }
    }
}
