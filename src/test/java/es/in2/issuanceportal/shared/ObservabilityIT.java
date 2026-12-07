package es.in2.issuanceportal.shared;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.LoggingEvent;
import ch.qos.logback.core.OutputStreamAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import es.in2.issuanceportal.TestcontainersConfiguration;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * The log line and the HTTP metric as the SDK's observability leaves them (conv-sdk-plataforma SDK-05): the portal
 * only includes {@code eudistack-logback-base.xml} and adds nothing of its own, so these tests check that what reaches
 * OpenObserve carries {@code tenantDomain} and the trace, and never personal data or {@code tenant.id}.
 */
@SpringBootTest
@AutoConfigureMockMvc
@AutoConfigureObservability
@Import(TestcontainersConfiguration.class)
class ObservabilityIT {

    /** The console appender of the SDK's Logback base. */
    private static final String CONSOLE_APPENDER = "EUDISTACK_CONSOLE";
    private static final String TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final String SPAN_ID = "00f067aa0ba902b7";
    private static final String JWT = "eyJhbGciOiJFUzI1NiJ9.eyJzdWIiOiJob2xkZXIifQ.c2lnbmF0dXJlLW9mLXRoZS10b2tlbg";

    @Autowired
    private MockMvc mvc;
    @Autowired
    private MeterRegistry meters;
    @Autowired
    private ObjectMapper json;

    @Test
    void jsonLine_eventOfATenant_carriesTenantDomainAndTrace() throws Exception {
        JsonNode line = encode(Level.ERROR, "Something failed",
                Map.of("tenantDomain", "sandbox", "traceId", TRACE_ID, "spanId", SPAN_ID));

        assertThat(line.path("service.name").asText()).isEqualTo("eudistack-enterprise-issuance-portal");
        assertThat(line.path("level").asText()).isEqualTo("ERROR");
        assertThat(line.path("tenantDomain").asText()).isEqualTo("sandbox");
        assertThat(line.path("tenant").asText()).isEqualTo("sandbox");
        assertThat(line.path("trace_id").asText()).isEqualTo(TRACE_ID);
        assertThat(line.path("span_id").asText()).isEqualTo(SPAN_ID);
        assertThat(line.has("tenant.id")).isFalse();
    }

    @Test
    void jsonLine_eventWithoutTenant_isPlatform() throws Exception {
        JsonNode line = encode(Level.INFO, "Started", Map.of());

        assertThat(line.path("tenantDomain").asText()).isEqualTo("platform");
        assertThat(line.path("tenant").asText()).isEqualTo("platform");
    }

    @Test
    void jsonLine_messageWithEmailAndJwt_isMasked() throws Exception {
        JsonNode line = encode(Level.WARN, "Code for holder@example.org rejected with Bearer " + JWT,
                Map.of("tenantDomain", "sandbox"));

        String message = line.path("message").asText();
        assertThat(message).doesNotContain("holder@example.org").doesNotContain(JWT).contains("***");
        assertThat(line.toString()).doesNotContain("holder@example.org").doesNotContain(JWT);
    }

    @Test
    void httpServerRequests_apiRequest_carryTenantOfTheSdkAndNoTenantId() throws Exception {
        mvc.perform(post("/issuance-portal/api/v1/journey")
                .contextPath("/issuance-portal")
                .with(request -> {
                    request.setServerName("sandbox.127.0.0.1.nip.io");
                    return request;
                }));

        assertThat(meters.find("http.server.requests").tag("tenant", "sandbox").timers()).isNotEmpty();
        assertThat(meters.find("http.server.requests").tagKeys("tenant.id").timers()).isEmpty();
    }

    @Test
    void httpServerRequests_healthWithoutTenant_isPlatform() throws Exception {
        mvc.perform(get("/issuance-portal/health").contextPath("/issuance-portal"));

        assertThat(meters.find("http.server.requests").tag("uri", "/health").tag("tenant", "platform").timers())
                .isNotEmpty();
    }

    private JsonNode encode(Level level, String message, Map<String, String> mdc) throws Exception {
        LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
        @SuppressWarnings("unchecked")
        OutputStreamAppender<ILoggingEvent> appender = (OutputStreamAppender<ILoggingEvent>)
                context.getLogger(Logger.ROOT_LOGGER_NAME).getAppender(CONSOLE_APPENDER);
        assertThat(appender).as("console appender of the SDK's Logback base").isNotNull();
        mdc.forEach(MDC::put);
        LoggingEvent event;
        try {
            event = new LoggingEvent(Logger.class.getName(), context.getLogger("es.in2.issuanceportal.Test"),
                    level, message, null, null);
            event.getMDCPropertyMap();
        } finally {
            MDC.clear();
        }
        return json.readTree(appender.getEncoder().encode(event));
    }
}
