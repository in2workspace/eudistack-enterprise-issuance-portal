package es.in2.issuanceportal.journey.infrastructure.web;

import ch.qos.logback.classic.spi.ILoggingEvent;
import es.in2.issuanceportal.TestcontainersConfiguration;
import es.in2.issuanceportal.shared.security.TestHolder;
import es.in2.issuanceportal.shared.tenant.TestTenants;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Every operation of the service with the audit publisher off, as it is by default and as the build without the audit
 * library always is: nothing is traced, neither in the log nor in an outbox.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import({TestcontainersConfiguration.class, JourneyFlowITSupport.Mail.class})
class NoAuditTrailFlowIT extends JourneyFlowITSupport {

    @BeforeEach
    void setUpTenant() {
        everythingWorks();
        configure(IDENTITY_ONLY_CONFIG);
    }

    @Nested
    @DisplayName("AC-03 — publisher off")
    class PublisherOff {

        @Test
        void everyOperation_publisherOff_writesNoAuditLogNorOutboxRow() throws Exception {
            // Arrange
            TestHolder complete = TestHolder.of(SANDBOX, holderRefs);
            TestHolder cancelled = TestHolder.of(SANDBOX, holderRefs);
            TestHolder disputing = TestHolder.of(SANDBOX, holderRefs);
            TestHolder inactive = TestHolder.of(SANDBOX, holderRefs);

            // Act
            completeAndEnd(complete);
            open(cancelled).andExpect(status().isCreated());
            mvc.perform(call(cancelled, "/journey/withdrawal")).andExpect(status().is2xxSuccessful());
            entitled(disputing);
            mvc.perform(call(disputing, "/entitlement/requests/r1/dispute")).andExpect(status().isNoContent());
            open(inactive).andExpect(status().isCreated());
            UUID journey = journeyOf(inactive);
            jdbc.sql("UPDATE \"sandbox_issuance_portal\".journey SET last_activity = now() - interval '1 hour' "
                    + "WHERE id = :id").param("id", journey).update();
            TestTenants.as(SANDBOX, () -> journeys.expireInactive(SANDBOX));
            sendIncident().andExpect(status().isAccepted());

            // Assert
            assertThat(jdbc.sql("SELECT state FROM \"sandbox_issuance_portal\".journey WHERE id = :id")
                    .param("id", journey).query(String.class).single()).isNotEqualTo("in_progress");
            assertThat(logs.events()).isNotEmpty().extracting(ILoggingEvent::getLoggerName)
                    .noneMatch(logger -> logger.startsWith("audit."));
            assertThat(jdbc.sql("SELECT to_regclass('public.audit_outbox') IS NULL")
                    .query(Boolean.class).single()).isTrue();
        }
    }
}
