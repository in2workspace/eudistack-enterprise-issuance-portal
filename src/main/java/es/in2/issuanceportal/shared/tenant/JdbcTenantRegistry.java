package es.in2.issuanceportal.shared.tenant;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;

/**
 * Reads {@code public.tenant_registry}, owned by the platform, outside any transaction: the pool user reads it as
 * itself, without a tenant role.
 */
@Component
public class JdbcTenantRegistry implements TenantRegistry {

    private final JdbcClient jdbc;

    public JdbcTenantRegistry(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public List<TenantId> tenantsWithJourneys() {
        return jdbc.sql("SELECT schema_name FROM public.tenant_registry WHERE status IN ('active', 'inactive') "
                        + "ORDER BY schema_name")
                .query(String.class)
                .list()
                .stream()
                .map(TenantId::parse)
                .flatMap(Optional::stream)
                .toList();
    }
}
