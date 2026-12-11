package es.in2.issuanceportal.journey.infrastructure.web;

import com.eudistack.tenancy.TenantContextKeys;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.JsonNode;
import es.in2.issuanceportal.journey.application.EmailVerificationService;
import es.in2.issuanceportal.journey.application.JourneyViewService;
import es.in2.issuanceportal.journey.domain.EmailLanguage;
import es.in2.issuanceportal.journey.domain.EmailVerification;
import es.in2.issuanceportal.session.api.HolderRef;
import es.in2.issuanceportal.shared.security.HolderPrincipal;
import es.in2.issuanceportal.shared.security.HolderRefs;
import es.in2.issuanceportal.shared.tenant.TenantId;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code POST /journey/email-verification} and {@code /code} of the contract (annex/openapi.yaml): sends the
 * holder's email a code, and checks the code the holder typed. The address of the limit per client is the one
 * the platform's proxies saw, never one the client wrote ({@code ClientAddressFilter}).
 */
@RestController
@RequestMapping("/api/v1/journey/email-verification")
class EmailVerificationController {

    private final EmailVerificationService service;
    private final JourneyViewService views;
    private final HolderRefs holders;

    EmailVerificationController(EmailVerificationService service, JourneyViewService views, HolderRefs holders) {
        this.service = service;
        this.views = views;
        this.holders = holders;
    }

    /** The code as sent: only text can be one (the contract says a string of 6 digits), a number is not. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record CheckRequest(JsonNode code) {

        String codeText() {
            return code != null && code.isTextual() ? code.asText() : null;
        }
    }

    /** The email as sent: a value that is not text is passed on as its JSON text, which is never an email. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record SendRequest(JsonNode email) {

        String emailText() {
            if (email == null || email.isNull()) {
                return null;
            }
            return email.isTextual() ? email.asText() : email.toString();
        }
    }

    @PostMapping
    @ResponseStatus(HttpStatus.ACCEPTED)
    EmailVerificationResponse send(@RequestAttribute(TenantContextKeys.TENANT) String tenantDomain, HttpServletRequest request, @AuthenticationPrincipal HolderPrincipal principal,
                                   @RequestHeader(value = HttpHeaders.ACCEPT_LANGUAGE, required = false) String acceptLanguage,
                                   @RequestBody(required = false) SendRequest body) {
        EmailVerification sent = service.send(new TenantId(tenantDomain), holders.of(principal),
                body == null ? null : body.emailText(), EmailLanguage.fromAcceptLanguage(acceptLanguage),
                request.getRemoteAddr());
        return EmailVerificationResponse.of(sent);
    }

    /** The journey as {@code GET /journey} gives it, so the interface sees at once that the email is verified. */
    @PostMapping("/code")
    JourneyResponse check(@RequestAttribute(TenantContextKeys.TENANT) String tenantDomain, HttpServletRequest request, @AuthenticationPrincipal HolderPrincipal principal,
                          @RequestBody(required = false) CheckRequest body) {
        TenantId tenant = new TenantId(tenantDomain);
        HolderRef holder = holders.of(principal);
        service.check(tenant, holder, body == null ? null : body.codeText(), request.getRemoteAddr());
        return JourneyResponse.of(views.current(tenant, holder));
    }
}
