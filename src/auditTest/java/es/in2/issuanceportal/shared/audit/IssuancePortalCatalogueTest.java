package es.in2.issuanceportal.shared.audit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** The check itself: if it accepted everything, the adapters' tests would prove nothing about the catalogue. */
class IssuancePortalCatalogueTest {

    private static final Map<String, Object> ENTITLEMENT = Map.of("attestation_type", "doctorid.sd.1",
            "adapter", "none", "identifier_type", "personal_id", "duration_ms", 12L);

    @Nested
    @DisplayName("AC-05 — what the catalogue accepts")
    class Accepts {

        @Test
        void violations_eventAsTheCatalogueDeclaresIt_reportsNothing() {
            // Arrange
            String eventType = "EntitlementChecked";

            // Act
            List<String> violations = IssuancePortalCatalogue.violations(eventType, "CheckEntitlement", "Denied",
                    "NotFound", ENTITLEMENT);

            // Assert
            assertThat(violations).isEmpty();
        }

        @Test
        void violations_optionalDetailLeftOut_reportsNothing() {
            // Arrange
            Map<String, Object> details = Map.of("request_id", "r1", "adapter", "http", "notice", "sent",
                    "duration_ms", 5);

            // Act
            List<String> violations = IssuancePortalCatalogue.violations("RequestDataDisputed", "DisputeRequestData",
                    "Success", null, details);

            // Assert
            assertThat(violations).isEmpty();
        }
    }

    @Nested
    @DisplayName("AC-05 — what the catalogue rejects")
    class Rejects {

        @Test
        void violations_unknownType_isReported() {
            // Arrange
            String eventType = "JourneyReopened";

            // Act
            List<String> violations = IssuancePortalCatalogue.violations(eventType, "Reopen", "Success", null, Map.of());

            // Assert
            assertThat(violations).containsExactly("JourneyReopened is not an event of the category");
        }

        @Test
        void violations_detailTheTypeDoesNotDeclare_isReported() {
            // Arrange
            Map<String, Object> details = Map.of("step", "identified", "state", "in_progress", "email", "a@b.test");

            // Act
            List<String> violations = IssuancePortalCatalogue.violations("JourneyStepReached", "ReachStep", "Success",
                    null, details);

            // Assert
            assertThat(violations).containsExactly("detail email is not declared");
        }

        @Test
        void violations_requiredDetailMissing_isReported() {
            // Arrange
            Map<String, Object> details = Map.of("step", "identified", "state", "in_progress");

            // Act
            List<String> violations = IssuancePortalCatalogue.violations("JourneyStarted", "StartJourney", "Success",
                    null, details);

            // Assert
            assertThat(violations).containsExactly("detail identification_method is required");
        }

        @Test
        void violations_booleanDetailAsText_isReported() {
            // Arrange
            Map<String, Object> details = Map.of("request_id", "r1", "has_process", "false");

            // Act
            List<String> violations = IssuancePortalCatalogue.violations("IssuanceRequestConfirmed",
                    "ConfirmIssuanceRequest", "Success", null, details);

            // Assert
            assertThat(violations).containsExactly("detail has_process is not a valid boolean");
        }

        @Test
        void violations_detailOfAnotherType_isReported() {
            // Arrange
            Map<String, Object> details = Map.of("incident_type", "billing");

            // Act
            List<String> violations = IssuancePortalCatalogue.violations("SupportIncidentDelivered",
                    "DeliverIncident", "Success", null, details);

            // Assert
            assertThat(violations).containsExactly("detail incident_type is not a valid enum");
        }

        @Test
        void violations_reasonOfAnotherResult_isReported() {
            // Arrange
            String reason = "InvalidCode";

            // Act
            List<String> violations = IssuancePortalCatalogue.violations("EmailVerificationCodeChecked",
                    "CheckVerificationCode", "Failure", reason, Map.of());

            // Assert
            assertThat(violations).contains("result Failure is not one of [Success, Denied]",
                    "reason InvalidCode is not a reason of Failure");
        }

        @Test
        void violations_deniedWithoutReason_isReported() {
            // Arrange
            String reason = null;

            // Act
            List<String> violations = IssuancePortalCatalogue.violations("EmailVerificationCodeRequested",
                    "SendVerificationCode", "Denied", reason, Map.of());

            // Assert
            assertThat(violations).containsExactly("result Denied needs a reason");
        }

        @Test
        void violations_successWithReason_isReported() {
            // Arrange
            String reason = "TooManyCodes";

            // Act
            List<String> violations = IssuancePortalCatalogue.violations("EmailVerificationCodeRequested",
                    "SendVerificationCode", "Success", reason, Map.of());

            // Assert
            assertThat(violations).containsExactly("a Success has no reason, and this one has TooManyCodes");
        }
    }

    @Nested
    @DisplayName("AC-05 — a detail required only for some outcomes")
    class ConditionalDetail {

        private final Map<String, Object> withProcess = Map.of("issuance_process_id", UUID.randomUUID());

        @Test
        void violations_issuanceSucceededWithoutProcess_isReported() {
            // Arrange
            Map<String, Object> details = Map.of();

            // Act
            List<String> violations = IssuancePortalCatalogue.violations("PortalIssuanceRequested", "RequestIssuance",
                    "Success", null, details);

            // Assert
            assertThat(violations).containsExactly("detail issuance_process_id is required");
        }

        @Test
        void violations_issuanceRejectedWithoutProcess_reportsNothing() {
            // Arrange
            Map<String, Object> details = Map.of("request_id", "r1");

            // Act
            List<String> violations = IssuancePortalCatalogue.violations("PortalIssuanceRequested", "RequestIssuance",
                    "Denied", "Rejected", details);

            // Assert
            assertThat(violations).isEmpty();
        }

        @Test
        void violations_onboardingFailedWithoutProcess_isReported() {
            // Arrange
            String reason = "OnboardingFailed";

            // Act
            List<String> violations = IssuancePortalCatalogue.violations("PortalIssuanceRequested", "RequestIssuance",
                    "Failure", reason, Map.of());

            // Assert
            assertThat(violations).containsExactly("detail issuance_process_id is required");
        }

        @Test
        void violations_onboardingFailedWithProcess_reportsNothing() {
            // Arrange
            String reason = "OnboardingFailed";

            // Act
            List<String> violations = IssuancePortalCatalogue.violations("PortalIssuanceRequested", "RequestIssuance",
                    "Failure", reason, withProcess);

            // Assert
            assertThat(violations).isEmpty();
        }
    }
}
