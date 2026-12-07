package es.in2.issuanceportal.journey.infrastructure.scheduling;

import es.in2.issuanceportal.AdminDatabase;
import es.in2.issuanceportal.TestcontainersConfiguration;
import es.in2.issuanceportal.journey.application.JourneyService;
import es.in2.issuanceportal.session.Holders;
import es.in2.issuanceportal.session.api.HolderIdentity;
import es.in2.issuanceportal.session.api.IdentifierType;
import es.in2.issuanceportal.session.api.PersonalIdentifier;
import es.in2.issuanceportal.shared.tenant.TenantId;
import es.in2.issuanceportal.shared.tenant.TenantRegistry;
import es.in2.issuanceportal.shared.tenant.TestTenants;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Clock;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@Import(TestcontainersConfiguration.class)
class JourneyExpiryJobIT {

    private static final TenantId KPMG = new TenantId("kpmg");

    @Autowired
    private JourneyService service;
    @Autowired
    private TenantRegistry tenants;
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private AdminDatabase jdbc;
    @Autowired
    private Clock clock;

    /** Each sweep holds the tenant's lock for 30 s: free it so no test depends on the order they run in. */
    @BeforeEach
    void releaseLock() {
        jdbc.sql("DELETE FROM \"kpmg_issuance_portal\".shedlock").update();
    }

    @Test
    @DisplayName("AC-04 — sweep_journeyInactiveForFifteenMinutes_withdrawsAsExpiredAndKeepsIt")
    void sweep_journeyInactiveForFifteenMinutes_withdrawsAsExpiredAndKeepsIt() {
        UUID journey = inactiveJourney();

        assertThat(sweep()).isTrue();

        assertThat(journeyRow(journey))
                .containsEntry("state", "withdrawn")
                .containsEntry("withdrawal_reason", "expired");
        assertThat(sessionRows(journey)).isZero();
    }

    @Test
    @DisplayName("AC-25 — sweep_completedJourneyInactiveForFifteenMinutes_endsItStaysCompletedAndDeletesItsData")
    void sweep_completedJourneyInactiveForFifteenMinutes_endsItStaysCompletedAndDeletesItsData() {
        UUID journey = inactiveJourney();
        jdbc.sql("UPDATE \"kpmg_issuance_portal\".journey SET state = 'completed', step = 'offer_obtained', "
                + "completed_at = now() - interval '20 minutes' WHERE id = :id").param("id", journey).update();

        assertThat(sweep()).isTrue();

        assertThat(journeyRow(journey)).containsEntry("state", "completed").containsEntry("withdrawal_reason", null);
        assertThat(jdbc.sql("SELECT ended_at IS NOT NULL AND completed_at IS NOT NULL FROM \"kpmg_issuance_portal\".journey "
                + "WHERE id = :id").param("id", journey).query(Boolean.class).single()).isTrue();
        assertThat(sessionRows(journey)).isZero();
    }

    @Test
    @DisplayName("AC-25 — sweep_completedJourneyWithRecentActivity_staysActive")
    void sweep_completedJourneyWithRecentActivity_staysActive() {
        UUID journey = inactiveJourney();
        jdbc.sql("UPDATE \"kpmg_issuance_portal\".journey SET state = 'completed', step = 'offer_obtained', "
                + "completed_at = now() - interval '20 minutes', last_activity = now() WHERE id = :id")
                .param("id", journey).update();

        sweep();

        assertThat(journeyRow(journey)).containsEntry("state", "completed");
        assertThat(jdbc.sql("SELECT ended_at IS NULL FROM \"kpmg_issuance_portal\".journey WHERE id = :id")
                .param("id", journey).query(Boolean.class).single()).isTrue();
        assertThat(sessionRows(journey)).isOne();
    }

    @Test
    @DisplayName("EC-05 — sweep_lockHeldByAnotherInstance_skipsTenant")
    void sweep_lockHeldByAnotherInstance_skipsTenant() {
        UUID journey = inactiveJourney();
        // Another instance holds the tenant's lock. The job uses database time, so lock_until does too.
        jdbc.sql("INSERT INTO \"kpmg_issuance_portal\".shedlock (name, lock_until, locked_at, locked_by) "
                        + "VALUES (:name, now() + interval '1 minute', now(), 'another-instance')")
                .param("name", JourneyExpiryJob.LOCK_NAME).update();

        assertThat(sweep()).isFalse();

        assertThat(journeyRow(journey)).containsEntry("state", "in_progress");
        assertThat(sessionRows(journey)).isOne();
    }

    @Test
    void run_tenantDeactivatedWithJourneysInProgress_stillDeletesTheirPersonalData() {
        UUID journey = inactiveJourney();
        jdbc.sql("UPDATE public.tenant_registry SET status = 'inactive' WHERE schema_name = 'kpmg'").update();
        try {
            job().run();

            assertThat(sessionRows(journey)).isZero();
            assertThat(journeyRow(journey)).containsEntry("withdrawal_reason", "expired");
        } finally {
            jdbc.sql("UPDATE public.tenant_registry SET status = 'active' WHERE schema_name = 'kpmg'").update();
        }
    }

    /** As the job sweeps a tenant: inside its context. */
    private boolean sweep() {
        return TestTenants.as(KPMG, () -> job().sweep(KPMG));
    }

    private JourneyExpiryJob job() {
        return new JourneyExpiryJob(service, tenants, jdbcTemplate, clock);
    }

    private UUID inactiveJourney() {
        UUID id = TestTenants.as(KPMG, () -> service.open(KPMG, Holders.next(), new HolderIdentity("Lucia",
                "Prueba Sintetica", new PersonalIdentifier(IdentifierType.PERSONAL_ID, "00000001R"), null), null))
                .journey().id();
        jdbc.sql("UPDATE \"kpmg_issuance_portal\".journey SET last_activity = now() - interval '16 minutes' WHERE id = :id")
                .param("id", id).update();
        return id;
    }

    private long sessionRows(UUID journeyId) {
        return jdbc.sql("SELECT count(*) FROM \"kpmg_issuance_portal\".journey_session WHERE journey_id = :j")
                .param("j", journeyId).query(Long.class).single();
    }

    private Map<String, Object> journeyRow(UUID id) {
        return jdbc.sql("SELECT state, withdrawal_reason FROM \"kpmg_issuance_portal\".journey WHERE id = :id")
                .param("id", id).query().singleRow();
    }
}
