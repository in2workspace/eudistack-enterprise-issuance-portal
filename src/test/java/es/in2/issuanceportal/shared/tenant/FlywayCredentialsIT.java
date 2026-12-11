package es.in2.issuanceportal.shared.tenant;

import es.in2.issuanceportal.IssuancePortalApplication;
import es.in2.issuanceportal.TestcontainersConfiguration;
import es.in2.issuanceportal.shared.security.VerifierTokensConfiguration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Tenant schemas are migrated at startup with the Flyway user, never with the pool user: without its user or its
 * password the service does not start, and the failure names the property (EUD-381 ES-03).
 */
@Testcontainers
class FlywayCredentialsIT {

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine")
            .withInitScript("db/tenant-registry.sql");

    @ParameterizedTest
    @ValueSource(strings = {"spring.flyway.user", "spring.flyway.password"})
    @DisplayName("ES-03 — start_flywayCredentialMissing_failsNamingTheProperty")
    void start_flywayCredentialMissing_failsNamingTheProperty(String missing) {
        assertThatThrownBy(() -> start(missing))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageStartingWith(missing + " is required");
    }

    /** Starts the service with every database setting but {@code missing}, which is given empty. */
    private static void start(String missing) {
        List<String> args = new ArrayList<>(List.of(
                "--server.port=0",
                "--spring.datasource.url=" + POSTGRES.getJdbcUrl(),
                "--spring.datasource.username=" + TestcontainersConfiguration.APP_USER,
                "--spring.datasource.password=" + TestcontainersConfiguration.APP_PASSWORD,
                "--spring.flyway.url=" + POSTGRES.getJdbcUrl(),
                "--spring.flyway.user=" + TestcontainersConfiguration.FLYWAY_USER,
                "--spring.flyway.password=" + TestcontainersConfiguration.FLYWAY_PASSWORD));
        args.removeIf(arg -> arg.startsWith("--" + missing + "="));
        args.add("--" + missing + "=");
        new SpringApplicationBuilder(IssuancePortalApplication.class, VerifierTokensConfiguration.class)
                .run(args.toArray(String[]::new))
                .close();
    }
}
