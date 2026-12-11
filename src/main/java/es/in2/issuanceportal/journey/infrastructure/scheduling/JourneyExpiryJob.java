package es.in2.issuanceportal.journey.infrastructure.scheduling;

import com.eudistack.tenancy.web.TenantContext;
import es.in2.issuanceportal.journey.application.JourneyService;
import es.in2.issuanceportal.shared.tenant.TenantId;
import es.in2.issuanceportal.shared.tenant.TenantRegistry;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.core.DefaultLockingTaskExecutor;
import net.javacrumbs.shedlock.core.LockConfiguration;
import net.javacrumbs.shedlock.core.LockingTaskExecutor;
import net.javacrumbs.shedlock.provider.jdbctemplate.JdbcTemplateLockProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Every minute, closes the sessions inactive for 15 minutes in every tenant of {@code public.tenant_registry} that
 * may hold journeys, {@code active} or {@code inactive}: a deactivated tenant must not keep personal data either
 * (design.md AD-4). {@code provisioning} and {@code failed} tenants are skipped: their schema may not be migrated
 * (EUD-381, P-3).
 *
 * <p>Each tenant is swept inside {@link TenantContext#runWithTenant}: its lock and its statements run in
 * transactions under the tenant's role, against the tables of its schema, and its log lines carry its
 * {@code tenantDomain}. Each tenant has its own ShedLock lock in its schema, so with several instances each tenant is
 * swept by one of them only. A failing tenant does not stop the others.
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "issuance-portal.expiry.enabled", havingValue = "true", matchIfMissing = true)
public class JourneyExpiryJob {

    static final String LOCK_NAME = "journey-expiry";
    /** Released before the next run even if an instance dies holding it. */
    private static final Duration LOCK_AT_MOST = Duration.ofSeconds(50);
    /** Held long enough that an instance whose clock is a few seconds behind does not sweep again. */
    private static final Duration LOCK_AT_LEAST = Duration.ofSeconds(30);

    private final JourneyService journeys;
    private final TenantRegistry tenants;
    private final JdbcTemplate jdbcTemplate;
    private final Clock clock;
    private final Map<TenantId, LockingTaskExecutor> executors = new ConcurrentHashMap<>();

    public JourneyExpiryJob(JourneyService journeys, TenantRegistry tenants, JdbcTemplate jdbcTemplate, Clock clock) {
        this.journeys = journeys;
        this.tenants = tenants;
        this.jdbcTemplate = jdbcTemplate;
        this.clock = clock;
    }

    @Scheduled(cron = "0 * * * * *")
    public void run() {
        for (TenantId tenant : tenants.tenantsWithJourneys()) {
            try {
                // Logged inside the tenant's context, so the failure carries its tenantDomain (EUD-381 EC-04); the
                // context ends with the tenant and the next one starts clean.
                TenantContext.runWithTenant(tenant.value(), () -> {
                    try {
                        sweep(tenant);
                    } catch (RuntimeException e) {
                        log.error("Journey expiry failed for tenant {}", tenant, e);
                    }
                });
            } catch (RuntimeException e) {
                // The SDK refuses to enter the context, as for a registry slug it does not accept: logged without a
                // tenantDomain, and the next tenant is still swept (EC-04).
                log.error("Journey expiry failed for tenant {}: its context could not be entered", tenant, e);
            }
        }
    }

    /**
     * Sweeps the tenant if this instance gets its lock. False when another instance holds it. Runs inside the
     * tenant's {@link TenantContext}: the lock table and the journeys are the ones of its schema.
     */
    boolean sweep(TenantId tenant) {
        LockConfiguration lock = new LockConfiguration(clock.instant(), LOCK_NAME, LOCK_AT_MOST, LOCK_AT_LEAST);
        LockingTaskExecutor.TaskResult<Integer> result;
        try {
            result = executor(tenant).executeWithLock(() -> journeys.expireInactive(tenant), lock);
        } catch (RuntimeException e) {
            throw e;
        } catch (Throwable e) {
            throw new IllegalStateException("Journey expiry failed", e);
        }
        if (result.wasExecuted() && result.getResult() > 0) {
            log.info("Closed {} inactive journey sessions for tenant {}", result.getResult(), tenant);
        }
        return result.wasExecuted();
    }

    /**
     * One executor per tenant, though the table is the same name in every schema: ShedLock remembers which lock rows
     * it has created, and one shared provider would take the row of a tenant for the row of the next. The provider
     * runs its statements in its own transactions, so they carry the tenant's role.
     */
    private LockingTaskExecutor executor(TenantId tenant) {
        return executors.computeIfAbsent(tenant, t -> new DefaultLockingTaskExecutor(new JdbcTemplateLockProvider(
                JdbcTemplateLockProvider.Configuration.builder()
                        .withJdbcTemplate(jdbcTemplate)
                        .withTableName("shedlock")
                        .usingDbTime()
                        .build())));
    }
}
