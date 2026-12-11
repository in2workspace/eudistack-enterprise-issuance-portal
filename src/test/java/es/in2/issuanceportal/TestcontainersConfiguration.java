package es.in2.issuanceportal;

import es.in2.issuanceportal.shared.security.VerifierTokensConfiguration;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.properties.TestcontainersPropertySourceAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistrar;
import org.testcontainers.containers.PostgreSQLContainer;

import java.util.ArrayList;
import java.util.List;

/**
 * A PostgreSQL with the platform's tenant registry, users and tenant roles, as EUD-380 leaves it locally
 * ({@code db/tenant-registry.sql}), and the simulated Verifier whose tokens the service validates
 * ({@link VerifierTokensConfiguration}). The service connects as in every environment: the pool as
 * {@value #APP_USER}, the tenant schemas migrated at startup as {@value #FLYWAY_USER}. Fixtures and checks go
 * through {@link AdminDatabase}, as the container's superuser.
 */
@TestConfiguration(proxyBeanMethods = false)
@Import({VerifierTokensConfiguration.class, TestcontainersPropertySourceAutoConfiguration.class})
public class TestcontainersConfiguration {

    public static final String APP_USER = "eudistack_app_user";
    public static final String APP_PASSWORD = "app";
    public static final String FLYWAY_USER = "eudistack_flyway_user";
    public static final String FLYWAY_PASSWORD = "flyway";

    /** The audit starter's own outbox script: on the classpath only in the build with the audit starter. */
    static final String AUDIT_OUTBOX_SCRIPT = "db/audit-outbox/V1__public_audit_outbox.sql";
    /** The privileges on the outbox, in the audit test resources. */
    static final String AUDIT_OUTBOX_GRANTS = "db/audit-outbox-grants.sql";

    /**
     * With the audit starter, the outbox is provisioned before the service starts, as the platform does where the
     * publisher is on: the pool user has no CREATE on {@code public}, so the starter only checks that it exists.
     */
    @Bean
    PostgreSQLContainer<?> postgres() {
        List<String> scripts = new ArrayList<>(List.of("db/tenant-registry.sql"));
        ClassLoader classLoader = TestcontainersConfiguration.class.getClassLoader();
        if (classLoader.getResource(AUDIT_OUTBOX_SCRIPT) != null
                && classLoader.getResource(AUDIT_OUTBOX_GRANTS) != null) {
            scripts.add(AUDIT_OUTBOX_SCRIPT);
            scripts.add(AUDIT_OUTBOX_GRANTS);
        }
        return new PostgreSQLContainer<>("postgres:17-alpine")
                .withInitScripts(scripts);
    }

    @Bean
    DynamicPropertyRegistrar databaseUsers(PostgreSQLContainer<?> postgres) {
        return registry -> {
            registry.add("spring.datasource.url", postgres::getJdbcUrl);
            registry.add("spring.datasource.username", () -> APP_USER);
            registry.add("spring.datasource.password", () -> APP_PASSWORD);
            registry.add("spring.flyway.url", postgres::getJdbcUrl);
            registry.add("spring.flyway.user", () -> FLYWAY_USER);
            registry.add("spring.flyway.password", () -> FLYWAY_PASSWORD);
        };
    }

    @Bean
    AdminDatabase adminDatabase(PostgreSQLContainer<?> postgres) {
        if (!postgres.isRunning()) {
            postgres.start();
        }
        return new AdminDatabase(new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(),
                postgres.getPassword()));
    }
}
