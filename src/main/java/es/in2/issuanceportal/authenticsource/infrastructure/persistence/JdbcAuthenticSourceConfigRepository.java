package es.in2.issuanceportal.authenticsource.infrastructure.persistence;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import es.in2.issuanceportal.authenticsource.application.port.AuthenticSourceConfigRepository;
import es.in2.issuanceportal.authenticsource.domain.config.AuthenticSourceConfig;
import es.in2.issuanceportal.authenticsource.domain.config.InvalidSourceConfigException;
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
 * The module's part of {@code portal_config} in the tenant's schema, cached like the rest of the
 * configuration (design.md AD-7). A missing or invalid configuration is never cached, so a fixed row is
 * seen at once; it is logged by field, never by value.
 *
 * <p>The row is read in a read-only transaction, the caller's or its own: the platform SDK assumes the tenant's role
 * only inside one, and outside it PostgreSQL refuses the table (EUD-381).
 */
@Slf4j
@Repository
class JdbcAuthenticSourceConfigRepository implements AuthenticSourceConfigRepository {

    static final Duration CACHE_TTL = Duration.ofMinutes(5);

    /** PostgreSQL {@code undefined_table}. */
    private static final String UNDEFINED_TABLE = "42P01";

    /** Table of the tenant's schema, found through the transaction's search_path. */
    private static final String TABLE = "portal_config";

    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final TransactionTemplate readOnly;
    private final Cache<TenantId, AuthenticSourceConfig> byTenant;

    JdbcAuthenticSourceConfigRepository(JdbcClient jdbc, ObjectMapper json,
                                        PlatformTransactionManager transactionManager, Clock clock,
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
    public Optional<AuthenticSourceConfig> find(TenantId tenant) {
        AuthenticSourceConfig cached = byTenant.getIfPresent(tenant);
        if (cached != null) {
            return Optional.of(cached);
        }
        Optional<AuthenticSourceConfig> loaded = load(tenant);
        loaded.ifPresent(config -> byTenant.put(tenant, config));
        return loaded;
    }

    /**
     * A tenant whose schema is not there yet (activated after this instance started: the schema is migrated on the
     * next start) has no configuration, never a 500 (EUD-381 EC-01). The undefined table is caught outside the
     * transaction, which it has already aborted, and only when that transaction is the read's own: inside a caller's
     * transaction it propagates, because hiding it would leave the caller working on an aborted transaction.
     */
    private Optional<AuthenticSourceConfig> load(TenantId tenant) {
        boolean ownTransaction = !TransactionSynchronizationManager.isActualTransactionActive();
        Optional<String> document;
        try {
            document = readOnly.execute(status -> jdbc.sql(
                            "SELECT config::text FROM " + TABLE + " WHERE tenant = :tenant")
                    .param("tenant", tenant.value())
                    .query(String.class)
                    .optional());
        } catch (BadSqlGrammarException e) {
            if (!ownTransaction || !UNDEFINED_TABLE.equals(e.getSQLException().getSQLState())) {
                throw e;
            }
            log.warn("Authentic source configuration of tenant {} unavailable: its table does not exist", tenant);
            return Optional.empty();
        }
        return document.flatMap(found -> parse(tenant, found));
    }

    private Optional<AuthenticSourceConfig> parse(TenantId tenant, String document) {
        try {
            AuthenticSourceConfigDocument parsed = json.readValue(document, AuthenticSourceConfigDocument.class);
            if (parsed == null) {
                log.warn("Authentic source configuration of tenant {} is empty", tenant);
                return Optional.empty();
            }
            return Optional.of(parsed.toDomain());
        } catch (InvalidSourceConfigException e) {
            log.warn("Authentic source configuration of tenant {} is invalid: {}", tenant, e.getMessage());
        } catch (JsonMappingException e) {
            log.warn("Authentic source configuration of tenant {} is invalid: wrong type at {}", tenant, path(e));
        } catch (JsonProcessingException _) {
            log.warn("Authentic source configuration of tenant {} is not valid JSON", tenant);
        }
        return Optional.empty();
    }

    private static String path(JsonMappingException e) {
        return e.getPath().stream()
                .map(ref -> ref.getFieldName() != null ? ref.getFieldName() : "[" + ref.getIndex() + "]")
                .collect(Collectors.joining("."));
    }
}
