package es.in2.issuanceportal.journey.infrastructure.walletunit;

import es.in2.issuanceportal.journey.application.port.OnboardingTickets;
import es.in2.issuanceportal.shared.systemtoken.SystemTokenProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;

@Configuration
class WalletUnitServiceConfiguration {

    /** Status and withdrawal are waited for less than the ticket: the QR asks every few seconds. */
    static final Duration QUICK_TIMEOUT = Duration.ofSeconds(3);

    @Bean
    OnboardingTickets onboardingTickets(WalletUnitServiceProperties properties, SystemTokenProvider systemTokens,
                                        Clock clock) {
        Duration timeout = properties.requestTimeout();
        Duration quickTimeout = timeout.compareTo(QUICK_TIMEOUT) < 0 ? timeout : QUICK_TIMEOUT;
        return new RestClientOnboardingTickets(client(timeout), client(quickTimeout), systemTokens, clock);
    }

    private static RestClient client(Duration timeout) {
        // HTTP/1.1: the JDK client's h2c upgrade of a cleartext POST with a body breaks on some servers.
        JdkClientHttpRequestFactory requests = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(timeout).build());
        requests.setReadTimeout(timeout);
        return RestClient.builder().requestFactory(requests).build();
    }
}
