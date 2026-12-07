package es.in2.issuanceportal.shared.tenant;

import es.in2.issuanceportal.AdminDatabase;
import es.in2.issuanceportal.TestcontainersConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@Import(TestcontainersConfiguration.class)
class JdbcTenantRegistryIT {

    @Autowired
    private TenantRegistry registry;
    @Autowired
    private AdminDatabase admin;

    /** The container is shared: the other tests expect only the tenants of the fixture. */
    @AfterEach
    void removeTenants() {
        admin.sql("DELETE FROM public.tenant_registry WHERE schema_name IN ('provisioned', 'broken')").update();
    }

    @Test
    void tenantsWithJourneys_mixedRegistry_listsActiveAndInactiveOnly() {
        admin.sql("INSERT INTO public.tenant_registry (schema_name, display_name, status) VALUES "
                + "('provisioned', 'Provisioning', 'provisioning'), ('broken', 'Failed', 'failed')").update();

        assertThat(registry.tenantsWithJourneys())
                .containsExactly(new TenantId("kpmg"), new TenantId("retired"), new TenantId("sandbox"));
    }
}
