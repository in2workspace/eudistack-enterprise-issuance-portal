package es.in2.issuanceportal.journey.application.port;

import es.in2.issuanceportal.shared.systemtoken.SystemTokenUnavailableException;
import es.in2.issuanceportal.shared.tenant.TenantId;

import java.util.Optional;
import java.util.UUID;

/**
 * The tenant's issuance API (design.md §3.3, AD-6): the portal asks it, as a system, for the attestation of
 * the holder and gets the credential offer back.
 */
public interface IssuanceApi {

    /**
     * Requests an issuance. Every attempt, including the retries after a network error, carries the same
     * idempotency key, and always the system token of the tenant, never the holder's.
     *
     * @throws IssuanceRejectedException       when the Issuer refuses the request or answers without a process or an offer
     * @throws IssuanceUnavailableException    when the Issuer does not answer, also after the retries
     * @throws SystemTokenUnavailableException when the tenant has no system token
     */
    IssuanceResult issue(TenantId tenant, UUID idempotencyKey, IssuanceRequest request);

    /**
     * Asks for a new credential offer of an issuance process that already exists, which voids the previous one: no
     * new process is created. Like {@link #issue}, always with the system token of the tenant and with the same
     * retries.
     *
     * @return the process with its new offer and when it expires
     * @throws OfferNotRenewableException      when the process is no longer a draft or has no offer to renew
     * @throws IssuanceRejectedException       when the Issuer refuses the request or answers without the offer
     * @throws IssuanceUnavailableException    when the Issuer does not answer, also after the retries
     * @throws SystemTokenUnavailableException when the tenant has no system token
     */
    IssuanceResult renewOffer(TenantId tenant, UUID processId);

    /**
     * The life-cycle status of a process ({@code life_cycle_status} of {@code GET /api/v1/issuances/{id}}, such as
     * {@code DRAFT}, {@code ISSUED} or {@code VALID}), with the system token of the tenant. One attempt, no retries:
     * it is asked repeatedly while the holder waits on the QR (UX CGCOM, punto 7).
     *
     * @return the status, or empty when the Issuer does not answer or does not give it
     */
    default Optional<String> lifeCycleStatus(TenantId tenant, UUID processId) {
        return Optional.empty();
    }
}
