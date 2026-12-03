package es.in2.issuanceportal.shared.audit;

import es.in2.issuanceportal.IssuancePortalApplication;
import es.in2.issuanceportal.shared.security.VerifierTokensConfiguration;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The service run with a database user that cannot create tables in {@code public}: with the audit publisher on and
 * no outbox, it must not start.
 */
@Testcontainers
class AuditOutboxWithoutPrivilegeIT {

    private static final String USER = "portal_without_create";
    private static final String PASSWORD = "portal_without_create";

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine")
            .withInitScript("db/tenant-registry.sql");

    /** The tenants' schemas are created by an owner, and then everything but {@code public} is granted to the user. */
    @BeforeAll
    static void prepareTheDatabase() {
        start(POSTGRES.getUsername(), POSTGRES.getPassword(), false).close();
        JdbcClient owner = JdbcClient.create(new DriverManagerDataSource(POSTGRES.getJdbcUrl(),
                POSTGRES.getUsername(), POSTGRES.getPassword()));
        owner.sql("CREATE ROLE " + USER + " LOGIN PASSWORD '" + PASSWORD + "'").update();
        owner.sql("REVOKE CREATE ON SCHEMA public FROM PUBLIC").update();
        owner.sql("GRANT SELECT ON ALL TABLES IN SCHEMA public TO " + USER).update();
        List<String> schemas = owner.sql("SELECT nspname FROM pg_namespace WHERE nspname LIKE '%_issuance_portal'")
                .query(String.class).list();
        assertThat(schemas).isNotEmpty();
        for (String schema : schemas) {
            owner.sql("GRANT USAGE, CREATE ON SCHEMA \"" + schema + "\" TO " + USER).update();
            owner.sql("GRANT ALL ON ALL TABLES IN SCHEMA \"" + schema + "\" TO " + USER).update();
            owner.sql("GRANT ALL ON ALL SEQUENCES IN SCHEMA \"" + schema + "\" TO " + USER).update();
        }
    }

    private static ConfigurableApplicationContext start(String user, String password, boolean publisher) {
        return new SpringApplicationBuilder(IssuancePortalApplication.class, VerifierTokensConfiguration.class)
                .run("--server.port=0",
                        "--spring.datasource.url=" + POSTGRES.getJdbcUrl(),
                        "--spring.datasource.username=" + user,
                        "--spring.datasource.password=" + password,
                        "--auditoria.publisher.enabled=" + publisher);
    }

    @Nested
    @DisplayName("ES-02 — publisher on without permission to create the outbox")
    class WithoutPermission {

        @Test
        void start_publisherOff_succeedsWithThatUser() {
            // Arrange
            boolean publisher = false;

            // Act
            try (ConfigurableApplicationContext context = start(USER, PASSWORD, publisher)) {

                // Assert
                assertThat(context.isRunning()).isTrue();
            }
        }

        @Test
        void start_publisherOnAndNoOutbox_fails() {
            // Arrange
            boolean publisher = true;

            // Act & Assert
            assertThatThrownBy(() -> start(USER, PASSWORD, publisher))
                    .rootCause()
                    .hasMessageContaining("permission denied for schema public");
        }
    }
}
