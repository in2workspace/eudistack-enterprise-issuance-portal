package es.in2.issuanceportal.shared.audit;

import es.in2.issuanceportal.IssuancePortalApplication;
import es.in2.issuanceportal.TestcontainersConfiguration;
import es.in2.issuanceportal.shared.security.VerifierTokensConfiguration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The service with the platform's pool user, {@value TestcontainersConfiguration#APP_USER}, which has no CREATE on
 * {@code public} (EUD-380): with the audit publisher on, it starts only where the outbox has been provisioned
 * beforehand, because the starter creates the table only when it is missing.
 */
@Testcontainers
class AuditOutboxWithoutPrivilegeIT {

    private static final String IMAGE = "postgres:17-alpine";

    /** The platform's database without the outbox. */
    @Container
    private static final PostgreSQLContainer<?> WITHOUT_OUTBOX = new PostgreSQLContainer<>(IMAGE)
            .withInitScript("db/tenant-registry.sql");

    /** The same database with the outbox and its privileges provisioned, as the audit order leaves it. */
    @Container
    private static final PostgreSQLContainer<?> WITH_OUTBOX = new PostgreSQLContainer<>(IMAGE)
            .withInitScripts("db/tenant-registry.sql", "db/audit-outbox/V1__public_audit_outbox.sql",
                    "db/audit-outbox-grants.sql");

    private static ConfigurableApplicationContext start(PostgreSQLContainer<?> postgres, boolean publisher) {
        return new SpringApplicationBuilder(IssuancePortalApplication.class, VerifierTokensConfiguration.class)
                .run("--server.port=0",
                        "--spring.datasource.url=" + postgres.getJdbcUrl(),
                        "--spring.datasource.username=" + TestcontainersConfiguration.APP_USER,
                        "--spring.datasource.password=" + TestcontainersConfiguration.APP_PASSWORD,
                        "--spring.flyway.url=" + postgres.getJdbcUrl(),
                        "--spring.flyway.user=" + TestcontainersConfiguration.FLYWAY_USER,
                        "--spring.flyway.password=" + TestcontainersConfiguration.FLYWAY_PASSWORD,
                        "--auditoria.publisher.enabled=" + publisher);
    }

    @Nested
    @DisplayName("ES-02 — publisher on without permission to create the outbox")
    class WithoutPermission {

        @Test
        void start_publisherOff_succeedsWithThePoolUser() {
            // Act
            try (ConfigurableApplicationContext context = start(WITHOUT_OUTBOX, false)) {

                // Assert
                assertThat(context.isRunning()).isTrue();
            }
        }

        @Test
        void start_publisherOnAndNoOutbox_fails() {
            // Act & Assert
            assertThatThrownBy(() -> start(WITHOUT_OUTBOX, true))
                    .rootCause()
                    .hasMessageContaining("permission denied for schema public");
        }

        @Test
        void start_publisherOnAndOutboxProvisioned_succeedsWithThePoolUser() {
            // Act
            try (ConfigurableApplicationContext context = start(WITH_OUTBOX, true)) {

                // Assert
                assertThat(context.isRunning()).isTrue();
            }
        }
    }
}
