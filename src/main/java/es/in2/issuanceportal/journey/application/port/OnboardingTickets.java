package es.in2.issuanceportal.journey.application.port;

import es.in2.issuanceportal.shared.tenant.TenantId;

import java.time.Duration;
import java.util.UUID;

/**
 * {@code POST /onboarding-tickets} of the tenant's Wallet Unit Service (design.md §3.4): a pre-registration
 * for a holder the portal has identified, with the credential offer the wallet resumes. Called as a system,
 * never with the holder's token, and not retried.
 */
public interface OnboardingTickets {

    /**
     * @param walletUnitServiceUrl the tenant's Wallet Unit Service, as configured in {@code onboarding}
     * @param credentialOffer      the offer exactly as the Issuer returned it
     * @param expiresIn            how long the ticket may last; the service may give a shorter one
     * @param personRef            the opaque reference of the person, {@code null} when the holder did not identify
     *                             with a personal identifier
     * @throws OnboardingTicketException when the ticket was not created, whatever the reason; with
     *                                   {@code EMAIL_OF_ANOTHER_PERSON} when the email is in the account of another person
     */
    OnboardingTicket request(TenantId tenant, String walletUnitServiceUrl, String email, String credentialOffer,
                             Duration expiresIn, String personRef);

    /**
     * {@code POST /onboarding-tickets/email-check}: whether the email is free for this person. False only when it is
     * in an account with another person reference. Called as a system, one attempt.
     *
     * @throws OnboardingTicketException when the service could not answer, whatever the reason; {@code NOT_SUPPORTED}
     *                                   for a service that does not have the call
     */
    boolean emailAvailable(TenantId tenant, String walletUnitServiceUrl, String email, String personRef);

    /** What the Wallet Unit Service says of a ticket that exists and has not expired. */
    enum Status {
        /** Nobody has opened it. */
        PENDING,
        /** The holder opened it (it was redeemed). */
        OPENED,
        /**
         * No such ticket for this system. The service answers the same for a ticket that was never there, that
         * expired without being opened, that belongs to another system and, for an account that already exists,
         * that was opened and deleted. Alone it does not say which.
         */
        GONE
    }

    /** The answer to a withdrawal. */
    enum Withdrawal {
        /** Withdrawn: nobody opened it and nobody can open it any more. */
        WITHDRAWN,
        /** It was opened already. */
        OPENED,
        /** No such ticket, or it expired: nothing was withdrawn. */
        GONE
    }

    /**
     * {@code GET /onboarding-tickets/{ticketId}}: whether the ticket was opened. Called as a system, one attempt.
     *
     * @throws OnboardingTicketException when the service could not answer, whatever the reason
     */
    Status status(TenantId tenant, String walletUnitServiceUrl, UUID ticketId);

    /**
     * {@code DELETE /onboarding-tickets/{ticketId}}: withdraws the ticket if, and only if, nobody opened it, in one
     * step at the service. Called as a system, one attempt.
     *
     * @throws OnboardingTicketException when the service could not answer, whatever the reason
     */
    Withdrawal withdraw(TenantId tenant, String walletUnitServiceUrl, UUID ticketId);
}
