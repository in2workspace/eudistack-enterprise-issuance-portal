package es.in2.issuanceportal.journey.infrastructure.persistence;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import es.in2.issuanceportal.journey.application.port.PortalConfigRepository;
import es.in2.issuanceportal.journey.domain.config.InvalidPortalConfigException;
import es.in2.issuanceportal.journey.domain.config.PortalConfig;
import es.in2.issuanceportal.shared.tenant.TenantId;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.BadSqlGrammarException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * {@code portal_config} in the tenant's schema. A valid configuration is cached, 5 minutes by default (design.md
 * AD-7), so an operator's change shows within that time without a deployment. A missing or invalid one is
 * never cached: once the tenant's row is loaded or fixed, the next request sees it.
 *
 * <p>The row is read in a read-only transaction, the caller's or its own: the platform SDK assumes the tenant's role
 * only inside one, and outside it PostgreSQL refuses the table (EUD-381).
 */
@Slf4j
@Repository
class JdbcPortalConfigRepository implements PortalConfigRepository {

    /** PostgreSQL {@code undefined_table}. */
    private static final String UNDEFINED_TABLE = "42P01";

    /** Table of the tenant's schema, found through the transaction's search_path. */
    private static final String TABLE = "portal_config";

    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final TransactionTemplate readOnly;
    private final Cache<TenantId, PortalConfig> byTenant;

    JdbcPortalConfigRepository(JdbcClient jdbc, ObjectMapper json, PlatformTransactionManager transactionManager,
                               Clock clock,
                               @Value("${issuance-portal.portal-config.cache-ttl:5m}") Duration cacheTtl) {
        this.jdbc = jdbc;
        this.json = json;
        this.readOnly = new TransactionTemplate(transactionManager);
        this.readOnly.setReadOnly(true);
        this.byTenant = Caffeine.newBuilder()
                .expireAfterWrite(cacheTtl)
                .maximumSize(1_000)
                .ticker(() -> TimeUnit.MILLISECONDS.toNanos(clock.millis()))
                .build();
    }

    @Override
    public Optional<PortalConfig> find(TenantId tenant) {
        PortalConfig cached = byTenant.getIfPresent(tenant);
        if (cached != null) {
            return Optional.of(cached);
        }
        Optional<PortalConfig> loaded = load(tenant);
        loaded.ifPresent(config -> byTenant.put(tenant, config));
        return loaded;
    }

    /**
     * A tenant whose schema is not there yet (activated after this instance started: the schema is migrated on the
     * next start) has no configuration: {@code config_unavailable}, never a 500. The undefined table is caught
     * outside the transaction, which it has already aborted, and only when that transaction is the read's own: inside
     * a caller's transaction it propagates, because hiding it would leave the caller working on an aborted
     * transaction.
     */
    private Optional<PortalConfig> load(TenantId tenant) {
        boolean ownTransaction = !TransactionSynchronizationManager.isActualTransactionActive();
        try {
            return readOnly.execute(status -> query(tenant));
        } catch (BadSqlGrammarException e) {
            if (!ownTransaction || !UNDEFINED_TABLE.equals(e.getSQLException().getSQLState())) {
                throw e;
            }
            log.warn("Portal configuration of tenant {} unavailable: its table does not exist", tenant);
            return Optional.empty();
        }
    }

    private Optional<PortalConfig> query(TenantId tenant) {
        return jdbc.sql("SELECT config::text FROM " + TABLE + " WHERE tenant = :tenant")
                .param("tenant", tenant.value())
                .query(String.class)
                .optional()
                .flatMap(document -> parse(tenant, document));
    }

    /** Logs which field is wrong, never a value: the message of a mapping error may quote the input. */
    private Optional<PortalConfig> parse(TenantId tenant, String document) {
        try {
            PortalConfigDocument parsed = json.readValue(document, PortalConfigDocument.class);
            if (parsed == null) {
                log.warn("Portal configuration of tenant {} is empty", tenant);
                return Optional.empty();
            }
            return Optional.of(parsed.toDomain());
        } catch (InvalidPortalConfigException e) {
            log.warn("Portal configuration of tenant {} is invalid: {}", tenant, e.getMessage());
        } catch (JsonMappingException e) {
            log.warn("Portal configuration of tenant {} is invalid: wrong type at {}", tenant, path(e));
        } catch (JsonProcessingException _) {
            log.warn("Portal configuration of tenant {} is not valid JSON", tenant);
        }
        return Optional.empty();
    }

    private static String path(JsonMappingException e) {
        return e.getPath().stream()
                .map(ref -> ref.getFieldName() != null ? ref.getFieldName() : "[" + ref.getIndex() + "]")
                .collect(Collectors.joining("."));
    }
}
