package es.in2.issuanceportal.journey.infrastructure.scheduling;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import com.eudistack.tenancy.TenantContextKeys;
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
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Clock;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

// The scheduled job is off: each test builds the instances it sweeps with, so a sweep of the scheduler can neither
// take a tenant's lock nor close a journey before the test does.
@SpringBootTest(properties = "issuance-portal.expiry.enabled=false")
@Import(TestcontainersConfiguration.class)
class JourneyExpiryJobIT {

    private static final TenantId KPMG = new TenantId("kpmg");
    private static final TenantId SANDBOX = new TenantId("sandbox");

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
        jdbc.sql("DELETE FROM \"sandbox_issuance_portal\".shedlock").update();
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
        return inactiveJourney(KPMG);
    }

    private UUID inactiveJourney(TenantId tenant) {
        UUID id = TestTenants.as(tenant, () -> service.open(tenant, Holders.next(), new HolderIdentity("Lucia",
                "Prueba Sintetica", new PersonalIdentifier(IdentifierType.PERSONAL_ID, "00000001R"), null), null))
                .journey().id();
        jdbc.sql("UPDATE " + TestTenants.schema(tenant) + ".journey SET last_activity = now() - interval '16 minutes' "
                + "WHERE id = :id").param("id", id).update();
        return id;
    }

    private Map<String, Object> journeyRow(TenantId tenant, UUID id) {
        return jdbc.sql("SELECT state, withdrawal_reason FROM " + TestTenants.schema(tenant) + ".journey WHERE id = :id")
                .param("id", id).query().singleRow();
    }

    private long sessionRows(UUID journeyId) {
        return jdbc.sql("SELECT count(*) FROM \"kpmg_issuance_portal\".journey_session WHERE journey_id = :j")
                .param("j", journeyId).query(Long.class).single();
    }

    private Map<String, Object> journeyRow(UUID id) {
        return jdbc.sql("SELECT state, withdrawal_reason FROM \"kpmg_issuance_portal\".journey WHERE id = :id")
                .param("id", id).query().singleRow();
    }

    @Test
    @DisplayName("AC-05 — run_twoTenants_sweepsEachInItsSchemaUnderItsRoleAndLogsItsTenant")
    void run_twoTenants_sweepsEachInItsSchemaUnderItsRoleAndLogsItsTenant() {
        UUID kpmgJourney = inactiveJourney(KPMG);
        UUID sandboxJourney = inactiveJourney(SANDBOX);
        installProbe(KPMG);
        installProbe(SANDBOX);
        try (RecordedLog log = RecordedLog.of(JourneyExpiryJob.class)) {
            job().run();

            assertThat(log.withMessage("Closed").stream().map(RecordedLog.Line::tenantDomain))
                    .contains("kpmg", "sandbox");
            log.withMessage("Closed").forEach(line ->
                    assertThat(line.message()).endsWith("tenant " + line.tenantDomain()));
            // What the sweep's own statements ran as, recorded by a trigger on each schema's journey table.
            assertThat(probeUsers(KPMG)).isNotEmpty().containsOnly("role_tenant_kpmg");
            assertThat(probeUsers(SANDBOX)).isNotEmpty().containsOnly("role_tenant_sandbox");
        } finally {
            removeProbe(KPMG);
            removeProbe(SANDBOX);
        }

        assertThat(journeyRow(KPMG, kpmgJourney)).containsEntry("withdrawal_reason", "expired");
        assertThat(journeyRow(SANDBOX, sandboxJourney)).containsEntry("withdrawal_reason", "expired");
        // The lock row is the one of the tenant's schema, though the SQL names no schema.
        assertThat(lockRows(KPMG)).isOne();
        assertThat(lockRows(SANDBOX)).isOne();
        assertThat(MDC.get(TenantContextKeys.TENANT)).isNull();
    }

    @Test
    @DisplayName("EC-04 — run_firstTenantFails_isLoggedWithItsTenantAndTheNextIsStillSwept")
    void run_firstTenantFails_isLoggedWithItsTenantAndTheNextIsStillSwept() {
        UUID kpmgJourney = inactiveJourney(KPMG);
        UUID sandboxJourney = inactiveJourney(SANDBOX);
        // kpmg is swept first (the registry is read in slug order); its role loses its schema.
        jdbc.sql("REVOKE USAGE ON SCHEMA \"kpmg_issuance_portal\" FROM role_tenant_kpmg").update();
        try (RecordedLog log = RecordedLog.of(JourneyExpiryJob.class)) {
            job().run();

            List<RecordedLog.Line> failures = log.withMessage("Journey expiry failed");
            assertThat(failures).filteredOn(line -> line.message().endsWith("tenant kpmg"))
                    .singleElement().extracting(RecordedLog.Line::tenantDomain).isEqualTo("kpmg");
            // No line of another tenant carries kpmg: the next tenant starts with its own context.
            failures.forEach(line -> assertThat(line.message()).endsWith("tenant " + line.tenantDomain()));
            assertThat(log.withMessage("Closed")).singleElement()
                    .extracting(RecordedLog.Line::tenantDomain).isEqualTo("sandbox");
        } finally {
            jdbc.sql("GRANT USAGE ON SCHEMA \"kpmg_issuance_portal\" TO role_tenant_kpmg").update();
        }

        assertThat(journeyRow(KPMG, kpmgJourney)).containsEntry("state", "in_progress");
        assertThat(journeyRow(SANDBOX, sandboxJourney)).containsEntry("withdrawal_reason", "expired");
        assertThat(MDC.get(TenantContextKeys.TENANT)).isNull();
    }

    @Test
    @DisplayName("EC-04 — run_registrySlugTheSdkRejects_isLoggedAndTheOthersAreStillSwept")
    void run_registrySlugTheSdkRejects_isLoggedAndTheOthersAreStillSwept() {
        UUID kpmgJourney = inactiveJourney(KPMG);
        UUID sandboxJourney = inactiveJourney(SANDBOX);
        // A slug the registry adapter accepts but the SDK does not (it must start with a letter). It sorts first.
        jdbc.sql("INSERT INTO public.tenant_registry (schema_name, display_name, status) "
                + "VALUES ('1acme', 'Digit first', 'active')").update();
        try (RecordedLog log = RecordedLog.of(JourneyExpiryJob.class)) {
            job().run();

            assertThat(log.withMessage("Journey expiry failed for tenant 1acme")).singleElement()
                    .extracting(RecordedLog.Line::tenantDomain).isNull();
            assertThat(log.withMessage("Closed").stream().map(RecordedLog.Line::tenantDomain))
                    .contains("kpmg", "sandbox");
        } finally {
            jdbc.sql("DELETE FROM public.tenant_registry WHERE schema_name = '1acme'").update();
        }

        assertThat(journeyRow(KPMG, kpmgJourney)).containsEntry("withdrawal_reason", "expired");
        assertThat(journeyRow(SANDBOX, sandboxJourney)).containsEntry("withdrawal_reason", "expired");
        assertThat(MDC.get(TenantContextKeys.TENANT)).isNull();
    }

    @Test
    @DisplayName("EC-05 — sweep_twoInstancesAtOnce_onlyOneTakesTheTenantsLock")
    void sweep_twoInstancesAtOnce_onlyOneTakesTheTenantsLock() throws Exception {
        UUID journey = inactiveJourney(KPMG);
        // Two instances: each job has its own lock executor, as two tasks of the service would.
        List<JourneyExpiryJob> instances = List.of(job(), job());
        CyclicBarrier start = new CyclicBarrier(instances.size());
        List<Boolean> swept;
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Boolean>> results = instances.stream().map(instance -> threads.submit(() -> {
                start.await();
                return TestTenants.as(KPMG, () -> instance.sweep(KPMG));
            })).toList();
            swept = results.stream().map(JourneyExpiryJobIT::join).toList();
        }

        assertThat(swept).containsExactlyInAnyOrder(true, false);
        assertThat(journeyRow(KPMG, journey)).containsEntry("withdrawal_reason", "expired");
        assertThat(lockRows(KPMG)).isOne();
    }

    private static <T> T join(Future<T> future) {
        try {
            return future.get();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private long lockRows(TenantId tenant) {
        return jdbc.sql("SELECT count(*) FROM " + TestTenants.schema(tenant) + ".shedlock WHERE name = :name")
                .param("name", JourneyExpiryJob.LOCK_NAME).query(Long.class).single();
    }

    /** A trigger that records the user of every update of the tenant's journeys, as the statement runs it. */
    private void installProbe(TenantId tenant) {
        String schema = TestTenants.schema(tenant);
        jdbc.sql("CREATE TABLE " + schema + ".sweep_probe (who text NOT NULL)").update();
        jdbc.sql("GRANT INSERT ON " + schema + ".sweep_probe TO role_tenant_" + tenant.value()).update();
        jdbc.sql("CREATE FUNCTION " + schema + ".record_sweeper() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN "
                + "INSERT INTO " + schema + ".sweep_probe (who) VALUES (current_user); RETURN NEW; END $$").update();
        jdbc.sql("CREATE TRIGGER sweep_probe AFTER UPDATE ON " + schema + ".journey FOR EACH ROW "
                + "EXECUTE FUNCTION " + schema + ".record_sweeper()").update();
    }

    private List<String> probeUsers(TenantId tenant) {
        return jdbc.sql("SELECT DISTINCT who FROM " + TestTenants.schema(tenant) + ".sweep_probe")
                .query(String.class).list();
    }

    private void removeProbe(TenantId tenant) {
        String schema = TestTenants.schema(tenant);
        jdbc.sql("DROP TRIGGER IF EXISTS sweep_probe ON " + schema + ".journey").update();
        jdbc.sql("DROP FUNCTION IF EXISTS " + schema + ".record_sweeper()").update();
        jdbc.sql("DROP TABLE IF EXISTS " + schema + ".sweep_probe").update();
    }

    /** The log lines of one logger while it is open, each with the tenantDomain of its MDC when it was written. */
    private static final class RecordedLog extends AppenderBase<ILoggingEvent> implements AutoCloseable {

        record Line(String message, String tenantDomain) {
        }

        private final Logger logger;
        private final List<Line> lines = new CopyOnWriteArrayList<>();

        private RecordedLog(Logger logger) {
            this.logger = logger;
        }

        static RecordedLog of(Class<?> type) {
            RecordedLog log = new RecordedLog((Logger) LoggerFactory.getLogger(type));
            log.start();
            log.logger.addAppender(log);
            return log;
        }

        @Override
        protected void append(ILoggingEvent event) {
            Map<String, String> mdc = new HashMap<>(event.getMDCPropertyMap());
            lines.add(new Line(event.getFormattedMessage(), mdc.get(TenantContextKeys.TENANT)));
        }

        List<Line> withMessage(String start) {
            return lines.stream().filter(line -> line.message().startsWith(start)).toList();
        }

        @Override
        public void close() {
            logger.detachAppender(this);
            stop();
        }
    }
}
