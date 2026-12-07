package es.in2.issuanceportal.architecture;

import ch.qos.logback.core.Appender;
import ch.qos.logback.core.Layout;
import ch.qos.logback.core.encoder.Encoder;
import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.lang.ArchRule;
import jakarta.servlet.Filter;
import org.springframework.http.server.observation.ServerRequestObservationConvention;

import javax.sql.DataSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAnyPackage;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/**
 * The rules, kept apart from the test that applies them so they can also be checked against
 * fixtures that break them on purpose.
 */
final class ArchitectureRules {

    static final String BASE = "es.in2.issuanceportal";
    static final List<String> MODULES = List.of("journey", "identification", "authenticsource");
    /** Modules that still have no classes: their rules may match nothing until their stories land. */
    static final Set<String> EMPTY_MODULES = Set.of("identification");
    /** What a module may use from another: its published package, nothing else. */
    static final String PUBLISHED = "api";

    private ArchitectureRules() {
    }

    /**
     * The domain depends on the JDK and on itself only: no infrastructure, no Spring, and none of the
     * shared web or tenant types either.
     */
    static final ArchRule DOMAIN_ONLY_DEPENDS_ON_JAVA_AND_DOMAIN = classes()
            .that().resideInAPackage("..domain..")
            .should().onlyDependOnClassesThat().resideInAnyPackage("java..", "..domain..");

    static final ArchRule APPLICATION_DOES_NOT_DEPEND_ON_INFRASTRUCTURE = noClasses()
            .that().resideInAPackage("..application..")
            .should().dependOnClassesThat().resideInAPackage("..infrastructure..");

    /** The session is the contract between modules (AD-3), so it cannot know any of them. */
    static final ArchRule SESSION_DOES_NOT_DEPEND_ON_MODULES = noClasses()
            .that().resideInAPackage(BASE + ".session..")
            .should().dependOnClassesThat().resideInAnyPackage(modulePackages(MODULES));

    static ArchRule moduleOnlyUsesPublishedPackagesOfOthers(String module) {
        List<String> others = new ArrayList<>(MODULES);
        others.remove(module);
        others.add("session");
        DescribedPredicate<JavaClass> internalsOfOthers = resideInAnyPackage(modulePackages(others))
                .and(DescribedPredicate.not(resideInAnyPackage(publishedPackages(others))))
                .as("internals of " + others);
        return noClasses()
                .that().resideInAPackage(BASE + "." + module + "..")
                .should().dependOnClassesThat(internalsOfOthers)
                .allowEmptyShould(EMPTY_MODULES.contains(module));
    }

    private static String[] modulePackages(List<String> modules) {
        return modules.stream().map(m -> BASE + "." + m + "..").toArray(String[]::new);
    }

    private static String[] publishedPackages(List<String> modules) {
        return modules.stream().map(m -> BASE + "." + m + "." + PUBLISHED + "..").toArray(String[]::new);
    }

    static List<ArchRule> moduleBoundaries() {
        return MODULES.stream().map(ArchitectureRules::moduleOnlyUsesPublishedPackagesOfOthers).toList();
    }

    // --- The platform SDK owns tenancy and observability (conv-sdk-plataforma SDK-02, SDK-05, SDK-06) ---

    /** WebMvc on virtual threads (AD-1): nothing of the reactive web stack or of R2DBC. */
    static final ArchRule NO_REACTIVE_STACK = noClasses()
            .should().dependOnClassesThat().resideInAnyPackage("org.springframework.web.reactive..", "io.r2dbc..")
            .as("no class depends on the reactive web stack or R2DBC");

    /** The SDK's tenant filter resolves the tenant: no filter of the portal does it again. */
    static final ArchRule NO_OWN_TENANT_FILTER = noClasses()
            .that().areAssignableTo(Filter.class)
            .should().haveSimpleNameContaining("Tenant")
            .orShould().dependOnClassesThat().resideInAPackage("com.eudistack.tenancy..")
            .as("no HTTP filter of the portal resolves the tenant");

    /** The SDK wraps the pool to assume the tenant role: no DataSource of the portal sits around it. */
    static final ArchRule NO_OWN_DATASOURCE_DECORATOR = noClasses()
            .should().beAssignableTo(DataSource.class)
            .as("no class of the portal is a DataSource");

    /** The tenant of http.server.requests and of the server span is the SDK's. */
    static final ArchRule NO_OWN_REQUEST_OBSERVATION_CONVENTION = noClasses()
            .should().beAssignableTo(ServerRequestObservationConvention.class)
            .as("no class of the portal is a request ObservationConvention");

    /** The three signals leave through the SDK's single OTLP gRPC channel. */
    static final ArchRule NO_OWN_OTLP_EXPORTER = noClasses()
            .should().dependOnClassesThat().resideInAnyPackage(
                    "io.opentelemetry.exporter..", "io.opentelemetry.sdk..", "io.micrometer.registry.otlp..")
            .as("no class of the portal builds an OTLP exporter");

    /** Every log line passes through the SDK's mask: no layout, encoder or appender of the portal. */
    static final ArchRule NO_OWN_LOG_OUTPUT = noClasses()
            .should().beAssignableTo(Layout.class)
            .orShould().beAssignableTo(Encoder.class)
            .orShould().beAssignableTo(Appender.class)
            // Structured arguments (net.logstash.logback.argument) are fields of the event, not output: allowed.
            .orShould().dependOnClassesThat().resideInAnyPackage("net.logstash.logback.encoder..",
                    "net.logstash.logback.layout..", "net.logstash.logback.appender..",
                    "net.logstash.logback.composite..", "net.logstash.logback.decorate..")
            .as("no class of the portal writes log output");

    static List<ArchRule> sdkOwnership() {
        return List.of(NO_REACTIVE_STACK, NO_OWN_TENANT_FILTER, NO_OWN_DATASOURCE_DECORATOR,
                NO_OWN_REQUEST_OBSERVATION_CONVENTION, NO_OWN_OTLP_EXPORTER, NO_OWN_LOG_OUTPUT);
    }
}
