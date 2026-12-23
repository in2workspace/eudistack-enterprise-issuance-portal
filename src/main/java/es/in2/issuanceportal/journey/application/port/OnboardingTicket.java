package es.in2.issuanceportal.journey.application.port;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * An onboarding ticket the Wallet Unit Service created. The address is a bearer secret: {@link #toString()}
 * never shows it.
 *
 * @param onboardingUrl the address the holder opens in the wallet
 * @param expiresAt     when the ticket stops being valid
 * @param ticketId      the pre-registration id the Wallet Unit Service gave it; not a secret and gives no access.
 *                      {@code null} when the service did not send one
 */
public record OnboardingTicket(String onboardingUrl, Instant expiresAt, UUID ticketId) {

    public OnboardingTicket(String onboardingUrl, Instant expiresAt) {
        this(onboardingUrl, expiresAt, null);
    }

    public OnboardingTicket {
        Objects.requireNonNull(onboardingUrl);
        Objects.requireNonNull(expiresAt);
    }

    @Override
    public String toString() {
        return "OnboardingTicket[expiresAt=" + expiresAt + ", ticketId=" + ticketId + ", onboardingUrl redacted]";
    }
}
