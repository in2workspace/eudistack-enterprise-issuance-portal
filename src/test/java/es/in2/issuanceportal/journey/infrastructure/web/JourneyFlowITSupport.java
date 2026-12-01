package es.in2.issuanceportal.journey.infrastructure.web;

import es.in2.issuanceportal.journey.RecordingEmailCodeMailer;
import es.in2.issuanceportal.journey.application.JourneyService;
import es.in2.issuanceportal.shared.security.TestHolder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

import java.util.UUID;

import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The operations of a whole journey over HTTP, with a source that confirms the identity only. What the audit trail
 * leaves of them is checked with the publisher on and off.
 */
abstract class JourneyFlowITSupport extends SystemIssuanceITSupport {

    static final String API = CONTEXT + "/api/v1";
    static final String SUPPORT_EMAIL = "support@example.test";
    static final String IDENTITY_ONLY_CONFIG = """
            {"texts": {}, "legal_links": {},
             "support": {"email": "support@example.test", "response_time": "48 hours"},
             "wallet_url": "https://sandbox.127.0.0.1.nip.io:4443/wallet",
             "attestation_type": "doctorid.sd.1",
             "data_placement": {"givenName": "identity.given_name", "familyName": "identity.family_name"},
             "onboarding": {"enabled": false}}""";
    static final String INCIDENT = """
            {"name": "Elena Ruiz", "email": "elena.ruiz@example.test", "phone": "600000000",
             "type": "access", "subject": "Cannot sign in", "description": "My secret description"}""";

    @TestConfiguration
    static class Mail {
        @Bean
        @Primary
        RecordingEmailCodeMailer recordingEmailCodeMailer() {
            return new RecordingEmailCodeMailer();
        }
    }

    @Autowired
    RecordingEmailCodeMailer mailer;
    @Autowired
    JourneyService journeys;

    /** Opens, confirms the entitlement, verifies the email after a wrong code, confirms, saves and leaves. */
    UUID completeAndEnd(TestHolder holder) throws Exception {
        entitled(holder);
        UUID journey = journeyOf(holder);
        sendCode(holder).andExpect(status().is2xxSuccessful());
        String code = RecordingEmailCodeMailer.codeOf(mailer.last());
        checkCode(holder, code.equals("000000") ? "111111" : "000000").andExpect(status().isBadRequest());
        checkCode(holder, code).andExpect(status().is2xxSuccessful());
        mvc.perform(confirmation(holder)).andExpect(status().isOk());
        mvc.perform(call(holder, "/journey/requests/r1/saved")).andExpect(status().isNoContent());
        mvc.perform(call(holder, "/journey/withdrawal")).andExpect(status().is2xxSuccessful());
        return journey;
    }

    TestHolder entitled(TestHolder holder) throws Exception {
        open(holder).andExpect(status().isCreated());
        mvc.perform(call(holder, "/entitlement")).andExpect(status().isOk());
        return holder;
    }

    TestHolder verified(TestHolder holder) throws Exception {
        entitled(holder);
        sendCode(holder).andExpect(status().is2xxSuccessful());
        checkCode(holder, RecordingEmailCodeMailer.codeOf(mailer.last())).andExpect(status().is2xxSuccessful());
        return holder;
    }

    ResultActions open(TestHolder holder) throws Exception {
        return mvc.perform(call(holder, "/journey"));
    }

    ResultActions sendCode(TestHolder holder) throws Exception {
        return mvc.perform(call(holder, "/journey/email-verification")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"" + EMAIL + "\"}"));
    }

    ResultActions checkCode(TestHolder holder, String code) throws Exception {
        return mvc.perform(codeCheck(holder, code));
    }

    static MockHttpServletRequestBuilder codeCheck(TestHolder holder, String code) {
        return call(holder, "/journey/email-verification/code")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"code\":\"" + code + "\"}");
    }

    /** An incident is sent before signing in: without a token. */
    ResultActions sendIncident() throws Exception {
        return mvc.perform(MockMvcRequestBuilders.post(API + "/incidents")
                .contextPath(CONTEXT)
                .with(host())
                .contentType(MediaType.APPLICATION_JSON)
                .content(INCIDENT));
    }

    static MockHttpServletRequestBuilder call(TestHolder holder, String path) {
        return MockMvcRequestBuilders.post(API + path)
                .contextPath(CONTEXT)
                .with(host())
                .with(holder.token());
    }
}
