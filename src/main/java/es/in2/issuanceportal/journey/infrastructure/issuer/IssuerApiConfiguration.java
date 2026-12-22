package es.in2.issuanceportal.journey.infrastructure.issuer;

import es.in2.issuanceportal.journey.application.port.IssuanceApi;
import es.in2.issuanceportal.shared.systemtoken.SystemTokenProvider;
import es.in2.issuanceportal.shared.tenant.PublicHostProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;

@Slf4j
@Configuration
class IssuerApiConfiguration {

    /** The status is asked again in a few seconds, so a slow answer is not waited for. */
    private static final Duration STATUS_TIMEOUT = Duration.ofSeconds(3);

    @Bean
    IssuanceApi issuanceApi(IssuerApiProperties properties, PublicHostProperties publicHosts,
                            SystemTokenProvider systemTokens, Clock clock) {
        log.info("Issuance API at {}, retrying a 503: {}", properties.issuerInternalUrl(), properties.retryOn503());
        Duration statusTimeout = STATUS_TIMEOUT.compareTo(properties.requestTimeout()) < 0
                ? STATUS_TIMEOUT : properties.requestTimeout();
        return new RestClientIssuanceApi(client(properties.requestTimeout()), client(statusTimeout), properties,
                publicHosts, systemTokens, clock);
    }

    private static RestClient client(Duration timeout) {
        // HTTP/1.1: the JDK client's h2c upgrade of a cleartext POST with a body breaks on some servers.
        JdkClientHttpRequestFactory requests = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(timeout).build());
        requests.setReadTimeout(timeout);
        return RestClient.builder().requestFactory(requests).build();
    }
}
