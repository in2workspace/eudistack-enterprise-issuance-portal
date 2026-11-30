package es.in2.issuanceportal.architecture;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** The same boundaries as {@code ArchitectureTest}, over the production code with the audit sources in it. */
class AuditArchitectureTest {

    private static final JavaClasses PRODUCTION = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .withImportOption(location -> !location.contains("/auditTest/"))
            .importPackages(ArchitectureRules.BASE);

    @Test
    void layerAndModuleRules_productionCodeWithTheAudit_haveNoViolations() {
        // Arrange
        assertThat(PRODUCTION.contain("es.in2.issuanceportal.shared.audit.AuditOutbox")).isTrue();

        // Act & Assert
        ArchitectureRules.DOMAIN_ONLY_DEPENDS_ON_JAVA_AND_DOMAIN.check(PRODUCTION);
        ArchitectureRules.APPLICATION_DOES_NOT_DEPEND_ON_INFRASTRUCTURE.check(PRODUCTION);
        ArchitectureRules.moduleBoundaries().forEach(rule -> rule.check(PRODUCTION));
        ArchitectureRules.SESSION_DOES_NOT_DEPEND_ON_MODULES.check(PRODUCTION);
    }
}
