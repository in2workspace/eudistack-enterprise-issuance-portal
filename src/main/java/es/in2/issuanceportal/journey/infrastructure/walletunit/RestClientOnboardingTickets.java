package es.in2.issuanceportal.journey.infrastructure.walletunit;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import es.in2.issuanceportal.journey.application.port.OnboardingTicket;
import es.in2.issuanceportal.journey.application.port.OnboardingTicketException;
import es.in2.issuanceportal.journey.application.port.OnboardingTicketException.Reason;
import es.in2.issuanceportal.journey.application.port.OnboardingTickets;
import es.in2.issuanceportal.shared.systemtoken.SystemToken;
import es.in2.issuanceportal.shared.systemtoken.SystemTokenProvider;
import es.in2.issuanceportal.shared.systemtoken.SystemTokenUnavailableException;
import es.in2.issuanceportal.shared.tenant.TenantId;
import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadConfig;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.concurrent.ConcurrentHashMap;

import static org.springframework.http.HttpHeaders.AUTHORIZATION;

/**
 * {@code POST /onboarding-tickets}, {@code GET} and {@code DELETE /onboarding-tickets/{ticketId}} of the tenant's
 * Wallet Unit Service (EUD-8 annex {@code openapi.yaml},
 * {@code createOnboardingTicket}; design.md §3.4).
 *
 * <p>The call carries the system token of the tenant, never the holder's (NFR-4). It adds no tenant or forwarded
 * headers: the configured address is the tenant's canonical wallet host, which already says which tenant it is.
 * There is one attempt, bounded by the configured wait. A 401 invalidates the cached token. Nothing of the
 * request, the ticket or the token is logged, and no cause is kept: a failure only becomes a reason.
 */
@Slf4j
final class RestClientOnboardingTickets implements OnboardingTickets {

    private static final String PATH = "/onboarding-tickets";
    private static final String EMAIL_OF_ANOTHER_PERSON = "email_of_another_person";
    private static final String BEARER = "Bearer ";

    /** Status and withdrawal calls in progress per tenant, and the circuit that stops them (as the issuance API's). */
    private static final int MAX_CONCURRENT_PER_TENANT = 20;
    private static final int CIRCUIT_MINIMUM_CALLS = 10;
    private static final float CIRCUIT_FAILURE_RATE_PERCENT = 50;
    private static final Duration CIRCUIT_WAIT_IN_OPEN_STATE = Duration.ofSeconds(30);

    private final RestClient http;
    private final RestClient quickHttp;
    private final Map<String, Bulkhead> bulkheads = new ConcurrentHashMap<>();
    private final Map<String, CircuitBreaker> circuitBreakers = new ConcurrentHashMap<>();
    private final SystemTokenProvider systemTokens;
    private final Clock clock;

    RestClientOnboardingTickets(RestClient http, RestClient quickHttp, SystemTokenProvider systemTokens,
                                Clock clock) {
        this.http = http;
        this.quickHttp = quickHttp;
        this.systemTokens = systemTokens;
        this.clock = clock;
    }

    @Override
    public OnboardingTicket request(TenantId tenant, String walletUnitServiceUrl, String email,
                                    String credentialOffer, Duration expiresIn, String personRef) {
        SystemToken token;
        try {
            token = systemTokens.tokenFor(tenant);
        } catch (SystemTokenUnavailableException e) {
            log.warn("No system token of tenant {} to request an onboarding ticket: {}", tenant, e.reason());
            throw new OnboardingTicketException(Reason.SYSTEM_TOKEN_UNAVAILABLE);
        }
        // The ticket lasts from when the service created it, which is not before the request left.
        Instant sentAt = clock.instant();
        Answer answer;
        try {
            answer = http.post()
                    .uri(stripTrailingSlash(walletUnitServiceUrl) + PATH)
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.APPLICATION_JSON)
                    .header(AUTHORIZATION, BEARER + token.value())
                    .body(new RequestBody(email, credentialOffer, expiresIn.toSeconds(), personRef))
                    .exchange((req, res) -> new Answer(res.getStatusCode(),
                            res.getStatusCode().is2xxSuccessful() ? res.bodyTo(ResponseBody.class) : null, null,
                            res.getStatusCode().value() == 409 && isEmailOfAnotherPerson(problemOf(res))));
        } catch (ResourceAccessException e) {
            log.warn("The Wallet Unit Service of tenant {} did not answer: {}", tenant,
                    e.getCause() == null ? "I/O error" : e.getCause().getClass().getSimpleName());
            throw new OnboardingTicketException(Reason.UNAVAILABLE);
        } catch (RestClientException _) {
            log.warn("The Wallet Unit Service of tenant {} sent a response that cannot be read", tenant);
            throw new OnboardingTicketException(Reason.UNEXPECTED_RESPONSE);
        }
        return ticketOf(tenant, answer, sentAt);
    }

    private OnboardingTicket ticketOf(TenantId tenant, Answer answer, Instant sentAt) {
        int status = answer.status.value();
        if (!answer.status.is2xxSuccessful()) {
            log.warn("The Wallet Unit Service of tenant {} answered {}", tenant, status);
            if (status == 401) {
                // The cached token may have been revoked or the Verifier rotated: the next request asks for another.
                systemTokens.invalidate(tenant);
                throw new OnboardingTicketException(Reason.NOT_AUTHORIZED);
            }
            if (answer.emailOfAnotherPerson) {
                throw new OnboardingTicketException(Reason.EMAIL_OF_ANOTHER_PERSON);
            }
            throw new OnboardingTicketException(
                    answer.status.is4xxClientError() ? Reason.REJECTED : Reason.UNAVAILABLE);
        }
        ResponseBody body = answer.body;
        if (body == null || body.onboardingUrl == null || body.onboardingUrl.isBlank()
                || body.expiresIn == null || body.expiresIn <= 0) {
            log.warn("The Wallet Unit Service of tenant {} answered {} without the address or the lifetime of the ticket",
                    tenant, status);
            throw new OnboardingTicketException(Reason.UNEXPECTED_RESPONSE);
        }
        log.info("Onboarding ticket obtained for tenant {}", tenant);
        return new OnboardingTicket(body.onboardingUrl, sentAt.plusSeconds(body.expiresIn),
                ticketIdOf(tenant, body.ticketId));
    }

    @Override
    public boolean emailAvailable(TenantId tenant, String walletUnitServiceUrl, String email, String personRef) {
        SystemToken token = tokenFor(tenant);
        return guarded("email-check", tenant,
                () -> checkEmail(tenant, token, walletUnitServiceUrl, email, personRef));
    }

    private boolean checkEmail(TenantId tenant, SystemToken token, String walletUnitServiceUrl, String email,
                               String personRef) {
        Answer answer = send(tenant, () -> quickHttp.post()
                .uri(stripTrailingSlash(walletUnitServiceUrl) + PATH + "/email-check")
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .header(AUTHORIZATION, BEARER + token.value())
                .body(new EmailCheckBody(email, personRef))
                .exchange((req, res) -> new Answer(res.getStatusCode(), null, null,
                        res.getStatusCode().is2xxSuccessful() ? res.bodyTo(EmailCheckAnswer.class) : null, false)));
        if (answer.status.value() == 404) {
            log.warn("The Wallet Unit Service of tenant {} does not have the email check", tenant);
            throw new OnboardingTicketException(Reason.NOT_SUPPORTED);
        }
        // A service that does not open this route to system tokens answers 401 to a good one: the token is kept.
        if (answer.status.value() == 401) {
            log.warn("The Wallet Unit Service of tenant {} answered 401 to the email check", tenant);
            throw new OnboardingTicketException(Reason.NOT_AUTHORIZED);
        }
        failIfNotSuccessful(tenant, answer);
        Boolean available = answer.emailCheck == null ? null : answer.emailCheck.available;
        if (available == null) {
            log.warn("The Wallet Unit Service of tenant {} answered the email check without a boolean", tenant);
            throw new OnboardingTicketException(Reason.UNEXPECTED_RESPONSE);
        }
        return available;
    }

    @Override
    public Status status(TenantId tenant, String walletUnitServiceUrl, UUID ticketId) {
        SystemToken token = tokenFor(tenant);
        return guarded("status", tenant, () -> readStatus(tenant, token, walletUnitServiceUrl, ticketId));
    }

    private Status readStatus(TenantId tenant, SystemToken token, String walletUnitServiceUrl, UUID ticketId) {
        Answer answer = send(tenant, () -> quickHttp.get()
                .uri(stripTrailingSlash(walletUnitServiceUrl) + PATH + "/" + ticketId)
                .accept(MediaType.APPLICATION_JSON)
                .header(AUTHORIZATION, BEARER + token.value())
                .exchange((req, res) -> new Answer(res.getStatusCode(), null,
                        res.getStatusCode().is2xxSuccessful() ? res.bodyTo(StatusBody.class) : null)));
        int code = answer.status.value();
        if (code == 404) {
            return Status.GONE;
        }
        failIfNotSuccessful(tenant, answer);
        String value = answer.statusBody == null ? null : answer.statusBody.status;
        if ("pending".equals(value)) {
            return Status.PENDING;
        }
        if ("opened".equals(value)) {
            return Status.OPENED;
        }
        log.warn("The Wallet Unit Service of tenant {} answered {} without a status it knows", tenant, code);
        throw new OnboardingTicketException(Reason.UNEXPECTED_RESPONSE);
    }

    @Override
    public Withdrawal withdraw(TenantId tenant, String walletUnitServiceUrl, UUID ticketId) {
        SystemToken token = tokenFor(tenant);
        return guarded("withdrawal", tenant, () -> delete(tenant, token, walletUnitServiceUrl, ticketId));
    }

    private Withdrawal delete(TenantId tenant, SystemToken token, String walletUnitServiceUrl, UUID ticketId) {
        Answer answer = send(tenant, () -> quickHttp.delete()
                .uri(stripTrailingSlash(walletUnitServiceUrl) + PATH + "/" + ticketId)
                .accept(MediaType.APPLICATION_JSON)
                .header(AUTHORIZATION, BEARER + token.value())
                .exchange((req, res) -> new Answer(res.getStatusCode(), null, null)));
        int code = answer.status.value();
        if (code == 204) {
            log.info("Onboarding ticket withdrawn for tenant {}", tenant);
            return Withdrawal.WITHDRAWN;
        }
        if (code == 409) {
            return Withdrawal.OPENED;
        }
        if (code == 404) {
            return Withdrawal.GONE;
        }
        failIfNotSuccessful(tenant, answer);
        // Any other success is not the answer of the contract: the ticket is not known to be withdrawn.
        log.warn("The Wallet Unit Service of tenant {} answered {} to a withdrawal", tenant, code);
        throw new OnboardingTicketException(Reason.UNEXPECTED_RESPONSE);
    }

    /**
     * One call, without retries, with the bulkhead and the circuit breaker of its operation and tenant, so status
     * checks never take what a withdrawal needs. Only an unavailable service counts against the circuit.
     */
    private <T> T guarded(String operation, TenantId tenant, Supplier<T> call) {
        String name = "onboarding-" + operation + "-" + tenant.value();
        Bulkhead bulkhead = bulkheads.computeIfAbsent(name, key -> Bulkhead.of(key, BulkheadConfig.custom()
                .maxConcurrentCalls(MAX_CONCURRENT_PER_TENANT)
                .maxWaitDuration(Duration.ZERO)
                .build()));
        CircuitBreaker circuit = circuitBreakers.computeIfAbsent(name, key -> CircuitBreaker.of(key,
                CircuitBreakerConfig.custom()
                        .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                        .slidingWindowSize(CIRCUIT_MINIMUM_CALLS)
                        .minimumNumberOfCalls(CIRCUIT_MINIMUM_CALLS)
                        .failureRateThreshold(CIRCUIT_FAILURE_RATE_PERCENT)
                        .waitDurationInOpenState(CIRCUIT_WAIT_IN_OPEN_STATE)
                        .permittedNumberOfCallsInHalfOpenState(1)
                        .recordException(e -> e instanceof OnboardingTicketException failure
                                && failure.reason() == Reason.UNAVAILABLE)
                        .build()));
        if (!bulkhead.tryAcquirePermission()) {
            log.debug("Too many {} calls of tenant {} in progress: not called", operation, tenant);
            throw new OnboardingTicketException(Reason.UNAVAILABLE);
        }
        try {
            return circuit.executeSupplier(call);
        } catch (CallNotPermittedException _) {
            log.debug("The {} circuit of tenant {} is open: not called", operation, tenant);
            throw new OnboardingTicketException(Reason.UNAVAILABLE);
        } finally {
            bulkhead.onComplete();
        }
    }

    private SystemToken tokenFor(TenantId tenant) {
        try {
            return systemTokens.tokenFor(tenant);
        } catch (SystemTokenUnavailableException e) {
            log.warn("No system token of tenant {} to ask the Wallet Unit Service: {}", tenant, e.reason());
            throw new OnboardingTicketException(Reason.SYSTEM_TOKEN_UNAVAILABLE);
        }
    }

    private Answer send(TenantId tenant, Supplier<Answer> call) {
        try {
            return call.get();
        } catch (ResourceAccessException e) {
            log.warn("The Wallet Unit Service of tenant {} did not answer: {}", tenant,
                    e.getCause() == null ? "I/O error" : e.getCause().getClass().getSimpleName());
            throw new OnboardingTicketException(Reason.UNAVAILABLE);
        } catch (RestClientException _) {
            log.warn("The Wallet Unit Service of tenant {} sent a response that cannot be read", tenant);
            throw new OnboardingTicketException(Reason.UNEXPECTED_RESPONSE);
        }
    }

    /** A 401 invalidates the cached token; any other failure becomes a reason. A 2xx passes. */
    private void failIfNotSuccessful(TenantId tenant, Answer answer) {
        if (answer.status.is2xxSuccessful()) {
            return;
        }
        int status = answer.status.value();
        log.warn("The Wallet Unit Service of tenant {} answered {}", tenant, status);
        if (status == 401) {
            systemTokens.invalidate(tenant);
            throw new OnboardingTicketException(Reason.NOT_AUTHORIZED);
        }
        throw new OnboardingTicketException(answer.status.is4xxClientError() ? Reason.REJECTED : Reason.UNAVAILABLE);
    }

    /**
     * The id is optional for the reader: a service that sends none, or one that is not a UUID, still gives a ticket.
     * The contract requires it, so it is warned: that ticket cannot be withdrawn nor seen as opened.
     */
    private static UUID ticketIdOf(TenantId tenant, String value) {
        if (value != null) {
            try {
                return UUID.fromString(value);
            } catch (IllegalArgumentException _) {
                // Warned below; the value itself is never logged.
            }
        }
        log.warn("The Wallet Unit Service of tenant {} sent a ticket without a valid id", tenant);
        return null;
    }

    private static String stripTrailingSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    private record Answer(HttpStatusCode status, ResponseBody body, StatusBody statusBody, EmailCheckAnswer emailCheck,
                          boolean emailOfAnotherPerson) {

        Answer(HttpStatusCode status, ResponseBody body, StatusBody statusBody) {
            this(status, body, statusBody, null, false);
        }

        Answer(HttpStatusCode status, ResponseBody body, StatusBody statusBody, boolean emailOfAnotherPerson) {
            this(status, body, statusBody, null, emailOfAnotherPerson);
        }
    }

    /** The code of a problem: the service writes it as the {@code type}, and accepts it as {@code code} too. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    private record ProblemBody(@JsonProperty("type") String type, @JsonProperty("code") String code) {
    }

    /** A body that cannot be read is no code: the 409 stays a plain rejection. */
    private static ProblemBody problemOf(RestClient.RequestHeadersSpec.ConvertibleClientHttpResponse response) {
        try {
            return response.bodyTo(ProblemBody.class);
        } catch (RestClientException _) {
            return null;
        }
    }

    private static boolean isEmailOfAnotherPerson(ProblemBody problem) {
        return problem != null && (EMAIL_OF_ANOTHER_PERSON.equals(problem.type)
                || EMAIL_OF_ANOTHER_PERSON.equals(problem.code));
    }

    /** The body of {@code POST /onboarding-tickets/email-check}. It holds the email. */
    private record EmailCheckBody(@JsonProperty("email") String email, @JsonProperty("personRef") String personRef) {

        @Override
        public String toString() {
            return "EmailCheckBody[redacted]";
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record EmailCheckAnswer(@JsonProperty("available") Boolean available) {
    }

    /** The body of {@code POST /onboarding-tickets}. It holds the email and the offer. */
    private record RequestBody(
            @JsonProperty("email") String email,
            @JsonProperty("credentialOffer") String credentialOffer,
            @JsonProperty("expiresIn") long expiresIn,
            @JsonProperty("personRef") @JsonInclude(JsonInclude.Include.NON_NULL) String personRef) {

        @Override
        public String toString() {
            return "RequestBody[expiresIn=" + expiresIn + "]";
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record ResponseBody(@JsonProperty("onboardingUrl") String onboardingUrl,
                                @JsonProperty("expiresIn") Long expiresIn,
                                @JsonProperty("ticketId") String ticketId) {

        @Override
        public String toString() {
            return "ResponseBody[expiresIn=" + expiresIn + "]";
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record StatusBody(@JsonProperty("status") String status) {
    }
}
