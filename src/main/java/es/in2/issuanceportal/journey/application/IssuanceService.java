package es.in2.issuanceportal.journey.application;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import es.in2.issuanceportal.journey.api.JourneyAccess;
import es.in2.issuanceportal.journey.application.port.IssuanceApi;
import es.in2.issuanceportal.journey.application.port.IssuanceRejectedException;
import es.in2.issuanceportal.journey.application.port.IssuanceRequest;
import es.in2.issuanceportal.journey.application.port.IssuanceResult;
import es.in2.issuanceportal.journey.application.port.IssuanceUnavailableException;
import es.in2.issuanceportal.journey.application.port.JourneyAuditTrail;
import es.in2.issuanceportal.journey.application.port.JourneyIssuanceRepository;
import es.in2.issuanceportal.journey.application.port.JourneyRepository;
import es.in2.issuanceportal.journey.application.port.OfferNotRenewableException;
import es.in2.issuanceportal.journey.application.port.OnboardingTicket;
import es.in2.issuanceportal.journey.application.port.OnboardingTicketException;
import es.in2.issuanceportal.journey.application.port.OnboardingTickets;
import es.in2.issuanceportal.shared.systemtoken.SystemTokenUnavailableException;
import es.in2.issuanceportal.journey.domain.IncompletePlacementException;
import es.in2.issuanceportal.journey.domain.IssuancePayload;
import es.in2.issuanceportal.journey.domain.EmailVerification;
import es.in2.issuanceportal.journey.domain.Journey;
import es.in2.issuanceportal.journey.domain.JourneyIssuance;
import es.in2.issuanceportal.journey.domain.JourneyState;
import es.in2.issuanceportal.journey.domain.config.Onboarding;
import es.in2.issuanceportal.journey.domain.config.ServiceSettings;
import es.in2.issuanceportal.session.api.EmailRecord;
import es.in2.issuanceportal.session.api.EmailVerificationRecord;
import es.in2.issuanceportal.session.api.EntitlementRecord;
import es.in2.issuanceportal.session.api.HolderIdentity;
import es.in2.issuanceportal.session.api.HolderRef;
import es.in2.issuanceportal.session.api.InvalidSectionException;
import es.in2.issuanceportal.session.api.IssuanceRecord;
import es.in2.issuanceportal.session.api.JourneySessions;
import es.in2.issuanceportal.session.api.Section;
import es.in2.issuanceportal.shared.error.ProblemCode;
import es.in2.issuanceportal.shared.error.ProblemException;
import es.in2.issuanceportal.shared.tenant.TenantId;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionOperations;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The holder's confirmation of one request: requests its issuance as a system and hands the offer back
 * (design.md §3.3, §3.7, AD-12, AD-16). Each request asks the Issuer once, with one idempotency key generated the
 * first time and kept with the request in the journey, with the verified email it was created with, for every retry
 * (EC-02), so a request ends with at most one issuance process, and two requests never share a key. If the holder
 * verifies another email before a request has its process, the key is replaced by a new one for that email; once
 * the process exists the request keeps its key and its process.
 *
 * <p>The journey's row is locked in two short transactions and never while the Issuer is asked: the first
 * checks the state, keeps the key and records the holder's confirmation (AD-23), the second keeps the process and the
 * offer and, with the first offer of the journey, completes it. No database connection waits for an external system.
 * Two confirmations of the same request at the same time share the key the first one stored (EC-03); the Issuer's
 * idempotency gives both the same process, and the one that finishes second answers with the offer the first stored.
 * The journey stays active after the first offer: the other requests are confirmed in the same journey, with the
 * email verified once.
 *
 * <p>In a tenant with onboarding, the ticket is requested between the Issuer's answer and the second
 * transaction, also outside any transaction, so an offer that cannot be turned into a ticket is never stored
 * nor given: the second transaction then keeps only the process, and the journey stays where it was
 * (AC-12, design.md §3.4).
 */
@Slf4j
@Service
public class IssuanceService {

    static final String DELIVERY = "ui";
    static final String GRANT_TYPE = "authorization_code";
    /** Longer than a withdrawal and the calls that follow it; only a renewal that never ended holds it this long. */
    private static final Duration WITHDRAWAL_HOLD = Duration.ofMinutes(1);
    /** How long before its offer the onboarding ticket expires (AC-11). */
    static final Duration TICKET_MARGIN = Duration.ofSeconds(60);
    /** How long the answer of a saved check is reused: less than the 4 s the QR waits between two of them. */
    static final Duration SAVED_CHECK_REUSE = Duration.ofSeconds(3);
    private static final int MAX_RECENT_CHECKS = 10_000;

    private final JourneyAccess access;
    private final JourneyRepository journeys;
    private final JourneyIssuanceRepository issuances;
    private final JourneySessions sessions;
    private final PortalConfigService configs;
    private final IssuanceApi issuance;
    private final OnboardingTickets tickets;
    private final JourneyAuditTrail trail;
    private final TransactionOperations transactions;
    private final Clock clock;
    /** What the last saved check of each offer found, in this instance. */
    private final Cache<SavedCheck, SavedState> recentChecks;

    IssuanceService(JourneyAccess access, JourneyRepository journeys, JourneyIssuanceRepository issuances,
                    JourneySessions sessions,
                    PortalConfigService configs, IssuanceApi issuance, OnboardingTickets tickets,
                    JourneyAuditTrail trail, TransactionOperations transactions, Clock clock) {
        this.access = access;
        this.journeys = journeys;
        this.issuances = issuances;
        this.sessions = sessions;
        this.configs = configs;
        this.issuance = issuance;
        this.tickets = tickets;
        this.trail = trail;
        this.transactions = transactions;
        this.clock = clock;
        this.recentChecks = Caffeine.newBuilder().maximumSize(MAX_RECENT_CHECKS).expireAfterWrite(SAVED_CHECK_REUSE)
                .ticker(() -> Duration.between(Instant.EPOCH, clock.instant()).toNanos()).build();
    }

    /**
     * The offer the holder gets. The issuance process is never part of it (AC-03).
     *
     * @param credentialOfferUri the offer exactly as the Issuer returned it
     * @param expiresAt          when the offer stops being valid
     * @param onboardingUrl      the wallet onboarding address; {@code null} in a tenant without onboarding
     * @param onboardingExpiresAt when that address stops being valid, before the offer; {@code null} with no address
     */
    public record Offer(String credentialOfferUri, Instant expiresAt, String onboardingUrl,
                        Instant onboardingExpiresAt) {

        @Override
        public String toString() {
            return "Offer[expiresAt=" + expiresAt + ", onboardingExpiresAt=" + onboardingExpiresAt
                    + ", credentialOfferUri and onboardingUrl redacted]";
        }
    }

    /** What the first transaction leaves ready: a new issuance, or the new offer of a request that has its process. */
    private sealed interface Plan permits Prepared, Renewal {
    }

    /** A request without a process: the issuance to ask for. */
    private record Prepared(UUID idempotencyKey, IssuanceRequest request, Onboarding onboarding, String requestId,
                            String personRef) implements Plan {
    }

    /**
     * A request with its process: the new offer to ask for (design.md §3.4).
     *
     * @param replaced the entry whose ticket is withdrawn first, as it was; {@code null} with no ticket to withdraw
     * @param expected the entry as the first transaction left it; {@code null} with none. If it holds another offer
     *                 later, another call renewed it
     * @param personRef the person reference of the journey, for the new ticket; {@code null} with none
     */
    private record Renewal(String requestId, UUID processId, String email, Onboarding onboarding,
                           IssuanceRecord.Entry replaced, IssuanceRecord.Entry expected, String personRef)
            implements Plan {

        /** A renewal that asks for the new offer only after it tries to withdraw the ticket of the previous one. */
        Renewal withdrawing(IssuanceRecord.Entry entry, IssuanceRecord.Entry marked) {
            return new Renewal(requestId, processId, email, onboarding, entry, marked, personRef);
        }

        /**
         * Whether the entry holds an offer other than the one this renewal started from. What is known of its ticket
         * does not count: this renewal itself, or a saved check, may change it.
         */
        boolean isSupersededBy(Optional<IssuanceRecord.Entry> current) {
            Optional<String> stored = current.flatMap(IssuanceRecord.Entry::offerUri);
            return stored.isPresent()
                    && !stored.equals(Optional.ofNullable(expected).flatMap(IssuanceRecord.Entry::offerUri));
        }
    }

    /** A saved check of one offer: another offer has another ticket, so it is never answered with this one's. */
    private record SavedCheck(TenantId tenant, UUID journeyId, String requestId, UUID ticketId) {
    }

    /**
     * What the portal knows of a request's offer: whether it is saved and whether its onboarding ticket was seen
     * opened.
     */
    public record SavedState(boolean saved, boolean opened) {
    }

    /** The journey has no verified email: {@code step_not_allowed}, like the rest, but its trace has its own reason. */
    private static final class EmailNotVerifiedException extends ProblemException {

        EmailNotVerifiedException() {
            super(ProblemCode.STEP_NOT_ALLOWED);
        }
    }

    /**
     * The email in the request is the one the holder verified with a code (EUD-358); the data, the request's own.
     *
     * @param requestId the request the holder confirms, as the journey returns it; one that is missing or does
     *                  not have its format is {@code bad_request} and leaves no event
     */
    public Offer confirm(TenantId tenant, HolderRef holder, String requestId) {
        requireValid(requestId);
        access.requireActive(tenant, holder);
        UUID journeyId = sessions.journeyOf(tenant, holder)
                .orElseThrow(() -> new ProblemException(ProblemCode.JOURNEY_CLOSED));
        Plan plan = accept(tenant, journeyId, requestId);
        // A request that already has its process is not issued again: it follows POST /journey/offers (§3.7 step 2).
        return switch (plan) {
            case Prepared prepared -> issueNew(tenant, journeyId, prepared);
            case Renewal renewal -> renew(tenant, journeyId, renewal);
        };
    }

    /**
     * First transaction: what {@link #prepare} checks and keeps, and the event of the accepted confirmation, together
     * or not at all. Without its event there is no confirmation (AD-23): if it cannot be staged, or the transaction
     * fails when it commits, no new key is kept and nothing is asked to any system. A refused confirmation undoes the
     * transaction, so its event is staged afterwards in one of its own.
     *
     * @throws ProblemException {@code service_unavailable} when the confirmation cannot be recorded
     */
    private Plan accept(TenantId tenant, UUID journeyId, String requestId) {
        AtomicBoolean accepted = new AtomicBoolean();
        try {
            return Objects.requireNonNull(transactions.execute(status -> {
                Plan plan = prepare(tenant, journeyId, requestId);
                accepted.set(true);
                trail.append(tenant, new JourneyAuditTrail.RequestConfirmed(UUID.randomUUID(), journeyId, requestId,
                        acceptedAs(plan), clock.instant()));
                return plan;
            }));
        } catch (RuntimeException e) {
            if (accepted.get()) {
                throw new ProblemException(ProblemCode.SERVICE_UNAVAILABLE, e);
            }
            refusalOf(e).ifPresent(reason -> traceRefusal(tenant, journeyId, requestId, reason));
            throw e;
        }
    }

    /**
     * Why the confirmation was refused; empty when the service failed before it could decide, such as an incomplete
     * configuration of the tenant, which is no refusal of the holder's confirmation.
     */
    private static Optional<JourneyAuditTrail.ConfirmationOutcome> refusalOf(RuntimeException failure) {
        return switch (failure) {
            case EmailNotVerifiedException _ -> Optional.of(JourneyAuditTrail.ConfirmationOutcome.EMAIL_NOT_VERIFIED);
            case ProblemException refused when refused.problem() == ProblemCode.JOURNEY_CLOSED ->
                    Optional.of(JourneyAuditTrail.ConfirmationOutcome.JOURNEY_CLOSED);
            case ProblemException refused when refused.problem() == ProblemCode.STEP_NOT_ALLOWED ->
                    Optional.of(JourneyAuditTrail.ConfirmationOutcome.REQUEST_NOT_AVAILABLE);
            default -> Optional.empty();
        };
    }

    /** A refusal changes nothing in the journey, so the holder gets it also when its event cannot be staged. */
    private void traceRefusal(TenantId tenant, UUID journeyId, String requestId,
                              JourneyAuditTrail.ConfirmationOutcome reason) {
        try {
            trail.append(tenant, new JourneyAuditTrail.RequestConfirmed(UUID.randomUUID(), journeyId, requestId,
                    reason, clock.instant()));
        } catch (RuntimeException e) {
            log.error("Could not record the refused confirmation of journey {}", journeyId, e);
        }
    }

    private static JourneyAuditTrail.ConfirmationOutcome acceptedAs(Plan plan) {
        return switch (plan) {
            case Prepared _ -> JourneyAuditTrail.ConfirmationOutcome.ACCEPTED;
            case Renewal _ -> JourneyAuditTrail.ConfirmationOutcome.ACCEPTED_WITH_PROCESS;
        };
    }

    /**
     * A new offer for a request that has its process (design.md §3.4), whether the address delivered for it
     * expired or still works (UX CGCOM, punto 3), or none was delivered because the ticket failed. No new process
     * is created. It is the holder's own request: see {@link #newOffer(TenantId, HolderRef, String, boolean)}.
     *
     * @throws ProblemException {@code step_not_allowed} when the request has no process or is saved;
     *                          {@code onboarding_unavailable} when the ticket cannot be obtained
     */
    public Offer newOffer(TenantId tenant, HolderRef holder, String requestId) {
        return newOffer(tenant, holder, requestId, false);
    }

    /**
     * A new offer. The onboarding ticket of the previous one is always withdrawn first, so at most one ticket of a
     * request can be redeemed: if the Wallet Unit Service does not answer the withdrawal, nothing is renewed. A ticket
     * that was opened or is already gone does not stop the holder's own request. With {@code onlyIfUnopened} the
     * portal asks by itself, and only when the Wallet Unit Service says nobody opened the ticket (and nobody can any
     * more) is the Issuer asked for the new offer. The Issuer voids the previous offer at once, even while the holder
     * is creating the wallet. The ticket is withdrawn outside the journey lock, like every call to another system.
     *
     * @throws ProblemException {@code offer_not_renewed} when {@code onlyIfUnopened} and the ticket was not
     *                          withdrawn for any reason, or the tenant has no onboarding tickets, or the request has
     *                          no ticket id (an offer from before it was kept); {@code onboarding_unavailable} when
     *                          the holder asked and the withdrawal failed; {@code step_not_allowed} when another call
     *                          renewed the offer meanwhile
     */
    public Offer newOffer(TenantId tenant, HolderRef holder, String requestId, boolean onlyIfUnopened) {
        requireValid(requestId);
        access.requireActive(tenant, holder);
        UUID journeyId = sessions.journeyOf(tenant, holder)
                .orElseThrow(() -> new ProblemException(ProblemCode.JOURNEY_CLOSED));
        Renewal renewal = Objects.requireNonNull(transactions.execute(status -> {
            Journey journey = lock(tenant, journeyId);
            if (!journey.isActive()) {
                throw new ProblemException(ProblemCode.JOURNEY_CLOSED);
            }
            String address = verifiedEmail(tenant, journeyId);
            Renewal plan = renewalOf(tenant, journeyId, requestId, address, settings(tenant), true);
            return setTicketAside(tenant, journeyId, plan, onlyIfUnopened);
        }));
        if (renewal.replaced() == null) {
            return renew(tenant, journeyId, renewal);
        }
        boolean withdrawn = withdraw(tenant, journeyId, renewal, onlyIfUnopened);
        try {
            return renew(tenant, journeyId, renewal);
        } catch (ProblemException e) {
            // The Issuer was not asked, or failed, after the ticket was withdrawn: the offer shown has no live ticket.
            if (withdrawn && e.problem() != ProblemCode.REQUEST_SAVED
                    && e.problem() != ProblemCode.ONBOARDING_UNAVAILABLE
                    && e.problem() != ProblemCode.EMAIL_OF_ANOTHER_PERSON) {
                forgetOffer(tenant, journeyId, renewal);
            }
            throw e;
        }
    }

    /**
     * With the journey locked, marks the request's entry as having its ticket withdrawn, so no saved check reads the
     * portal's own withdrawal as the holder opening it and no other renewal starts meanwhile. With {@code onlyIfUnopened} there must be one that was not
     * seen opened: a tenant without onboarding tickets has no signal of it, and an offer kept before the ticket id was
     * has none to withdraw, so nothing may be renewed.
     */
    private Renewal setTicketAside(TenantId tenant, UUID journeyId, Renewal plan, boolean onlyIfUnopened) {
        IssuanceRecord section = readIssuance(tenant, journeyId).orElseGet(IssuanceRecord::empty);
        Optional<IssuanceRecord.Entry> entry = section.entry(plan.requestId())
                .filter(current -> plan.onboarding().enabled() && current.ticketId() != null);
        if (onlyIfUnopened && (entry.isEmpty() || entry.get().ticketOpened())) {
            throw new ProblemException(ProblemCode.OFFER_NOT_RENEWED);
        }
        if (entry.isEmpty()) {
            return plan;
        }
        IssuanceRecord.Entry replaced = entry.get().withTicketWithdrawingUntil(null);
        IssuanceRecord.Entry marked = replaced.withTicketWithdrawingUntil(clock.instant().plus(WITHDRAWAL_HOLD));
        sessions.write(tenant, journeyId, Section.ISSUANCE, section.with(plan.requestId(), marked).toJson());
        return plan.withdrawing(replaced, marked);
    }

    /**
     * Outside any transaction. A ticket that was not withdrawn goes back to its entry. If the withdrawal failed, the
     * ticket may still be redeemable, so nothing is renewed. With {@code onlyIfUnopened} only {@code 204} lets the
     * Issuer be asked: every other answer renews nothing.
     *
     * @return whether the ticket was withdrawn
     */
    private boolean withdraw(TenantId tenant, UUID journeyId, Renewal plan, boolean onlyIfUnopened) {
        OnboardingTickets.Withdrawal result;
        try {
            result = tickets.withdraw(tenant, plan.onboarding().walletUnitServiceUrl(), plan.replaced().ticketId());
        } catch (RuntimeException e) {
            // Also what the adapter does not map, as an invalid address: the entry must get its ticket back.
            log.warn("Onboarding ticket of journey {} not withdrawn: {}", journeyId,
                    e instanceof OnboardingTicketException failure ? failure.reason() : e.getClass().getSimpleName());
            giveTicketBack(tenant, journeyId, plan, false);
            throw new ProblemException(onlyIfUnopened
                    ? ProblemCode.OFFER_NOT_RENEWED : ProblemCode.ONBOARDING_UNAVAILABLE);
        }
        if (result == OnboardingTickets.Withdrawal.WITHDRAWN) {
            return true;
        }
        log.info("Onboarding ticket of journey {} not withdrawn: {}", journeyId, result);
        giveTicketBack(tenant, journeyId, plan, result == OnboardingTickets.Withdrawal.OPENED);
        if (onlyIfUnopened) {
            throw new ProblemException(ProblemCode.OFFER_NOT_RENEWED);
        }
        return false;
    }

    /** Puts the entry back as it was, if nothing else changed it meanwhile. Never throws. */
    private void giveTicketBack(TenantId tenant, UUID journeyId, Renewal plan, boolean opened) {
        try {
            replaceEntrySetAside(tenant, journeyId, plan, opened ? plan.replaced().opened() : plan.replaced());
        } catch (RuntimeException e) {
            log.warn("Could not keep the onboarding ticket of journey {}", journeyId, e);
        }
    }

    /**
     * The ticket was withdrawn and the new offer did not come: the old offer is dropped, as when a new ticket fails,
     * so the next call renews. Short transaction; a failure here is only logged, and then the entry keeps the voided
     * offer without a ticket id: it reads as not opened and only the holder's own request renews it.
     */
    private void forgetOffer(TenantId tenant, UUID journeyId, Renewal plan) {
        try {
            replaceEntrySetAside(tenant, journeyId, plan,
                    IssuanceRecord.Entry.withKey(plan.replaced().idempotencyKey(), plan.replaced().email()));
        } catch (RuntimeException e) {
            log.error("Could not drop the withdrawn offer of journey {}", journeyId, e);
        }
    }

    /** With the journey locked, writes the entry only if it is still the one marked for this withdrawal. */
    private void replaceEntrySetAside(TenantId tenant, UUID journeyId, Renewal plan, IssuanceRecord.Entry next) {
        transactions.executeWithoutResult(status -> {
            Journey journey = lock(tenant, journeyId);
            if (!journey.isActive()) {
                return;
            }
            IssuanceRecord section = readIssuance(tenant, journeyId).orElseGet(IssuanceRecord::empty);
            section.entry(plan.requestId())
                    .filter(plan.expected()::equals)
                    .ifPresent(entry -> sessions.write(tenant, journeyId, Section.ISSUANCE,
                            section.with(plan.requestId(), next).toJson()));
        });
    }

    /**
     * The portal cannot have given an id without the format, so it identifies no request (AD-26). It is refused before
     * the journey is read, and the value received reaches no event and no log.
     */
    private static void requireValid(String requestId) {
        if (!EntitlementRecord.isRequestId(requestId)) {
            throw new ProblemException(ProblemCode.BAD_REQUEST);
        }
    }

    private Offer issueNew(TenantId tenant, UUID journeyId, Prepared prepared) {
        String requestId = prepared.requestId();
        IssuanceResult issued = request(tenant, journeyId, prepared);
        boolean ticketNeeded = prepared.onboarding().enabled();
        AtomicBoolean emailOfAnotherPerson = new AtomicBoolean();
        OnboardingTicket ticket = ticketNeeded
                ? requestTicket(tenant, journeyId, prepared.onboarding(), prepared.request().email(),
                        prepared.personRef(), issued, emailOfAnotherPerson) : null;
        JourneyAuditTrail.IssuanceOutcome outcome = ticketNeeded && ticket == null
                ? JourneyAuditTrail.IssuanceOutcome.ONBOARDING_FAILED : JourneyAuditTrail.IssuanceOutcome.ISSUED;
        AtomicBoolean repeated = new AtomicBoolean();
        Optional<Offer> offer;
        try {
            offer = Objects.requireNonNull(transactions.execute(status -> finish(tenant, journeyId, prepared, issued,
                    ticketNeeded, ticket, repeated)));
        } finally {
            // Also when the journey closed meanwhile. A confirmation that found the process already recorded by a
            // parallel one created nothing: that one traces the request (EC-04).
            if (!repeated.get()) {
                trace(tenant, journeyId, requestId, outcome, issued.processId());
            }
        }
        // The process is kept, the offer is not given: without the ticket the holder could not use it in the wallet.
        return offer.orElseThrow(() -> ticketFailure(tenant, journeyId, requestId, emailOfAnotherPerson.get()));
    }

    /** The answer when the offer is not given for lack of a ticket, after the process was kept. */
    private ProblemException ticketFailure(TenantId tenant, UUID journeyId, String requestId,
                                           boolean emailOfAnotherPerson) {
        if (!emailOfAnotherPerson) {
            return new ProblemException(ProblemCode.ONBOARDING_UNAVAILABLE);
        }
        undoEmailVerification(tenant, journeyId, requestId);
        return new ProblemException(ProblemCode.EMAIL_OF_ANOTHER_PERSON);
    }

    /**
     * With the journey locked, checks what the request needs, among it the verified email and that the request is one
     * of the journey that can be issued, and keeps a new idempotency key if the request has none for that email.
     * Anything that makes it fail leaves the journey as it was.
     */
    private Plan prepare(TenantId tenant, UUID journeyId, String requestId) {
        Journey journey = lock(tenant, journeyId);
        if (!journey.isActive()) {
            throw new ProblemException(ProblemCode.JOURNEY_CLOSED);
        }
        // Always the one in the session: a retry after onboarding_unavailable needs no new code (EC-05). Before the
        // rest: a journey without a confirmed entitlement cannot have it verified, so that is why it is refused.
        String address = verifiedEmail(tenant, journeyId);
        HolderIdentity identity = identity(tenant, journeyId);
        EntitlementRecord entitlement = entitlement(tenant, journeyId);
        ServiceSettings settings = settings(tenant);
        EntitlementRecord.Request confirmed = entitlement.request(requestId)
                .orElseThrow(() -> new ProblemException(ProblemCode.STEP_NOT_ALLOWED));
        if (processOf(tenant, journeyId, requestId).isPresent()) {
            return renewalOf(tenant, journeyId, requestId, address, settings, false);
        }
        requireAvailable(confirmed);
        Map<String, Object> payload = payload(tenant, settings, identity, confirmed.claims());
        IssuanceRecord section = readIssuance(tenant, journeyId).orElseGet(IssuanceRecord::empty);
        Optional<IssuanceRecord.Entry> issued = section.entry(requestId);
        UUID key;
        if (issued.isPresent() && issued.get().isForEmail(address)) {
            key = issued.get().idempotencyKey();
        } else {
            // First confirmation of the request, or the holder verified another email after a failed one: the Issuer
            // has no process for the old key (the request has none), so a new key goes with the new email (EUD-358).
            key = UUID.randomUUID();
            sessions.write(tenant, journeyId, Section.ISSUANCE,
                    section.with(requestId, IssuanceRecord.Entry.withKey(key, address)).toJson());
        }
        return new Prepared(key, new IssuanceRequest(settings.attestationType(), payload, address,
                DELIVERY, GRANT_TYPE), settings.onboarding(), requestId, identity.personRef());
    }

    private Optional<JourneyIssuance> processOf(TenantId tenant, UUID journeyId, String requestId) {
        return issuances.findByJourney(tenant, journeyId).stream()
                .filter(process -> process.requestId().equals(requestId)).findFirst();
    }

    /** A request without a process is confirmed only if the source says it is available; otherwise {@code step_not_allowed}. */
    private static void requireAvailable(EntitlementRecord.Request request) {
        if (request.status() != EntitlementRecord.Status.AVAILABLE) {
            throw new ProblemException(ProblemCode.STEP_NOT_ALLOWED);
        }
    }

    /**
     * The new offer of a request with its process. A request that has no process, is saved, or is under review because
     * the holder said its data is not correct is {@code step_not_allowed}. So is one whose address still works, unless
     * {@code evenIfAddressWorks}: the current offer keeps serving (design.md §3.4 step 2).
     *
     * @param evenIfAddressWorks {@code true} for an explicit new offer (POST /journey/offers): a new address is given
     *                           also while the previous one still works (UX CGCOM, punto 3), because the onboarding
     *                           address is single use. A repeated confirmation keeps the address that works.
     */
    private Renewal renewalOf(TenantId tenant, UUID journeyId, String requestId, String address,
                              ServiceSettings settings, boolean evenIfAddressWorks) {
        JourneyIssuance process = processOf(tenant, journeyId, requestId)
                .orElseThrow(() -> new ProblemException(ProblemCode.STEP_NOT_ALLOWED));
        if (process.isSaved()) {
            throw new ProblemException(ProblemCode.STEP_NOT_ALLOWED);
        }
        // The holder said its data is not correct: no more offers of it in this journey (ac.md AC-06).
        boolean underReview = entitlement(tenant, journeyId).request(requestId)
                .map(request -> request.status() == EntitlementRecord.Status.UNDER_REVIEW).orElse(false);
        if (underReview) {
            throw new ProblemException(ProblemCode.STEP_NOT_ALLOWED);
        }
        Optional<IssuanceRecord.Entry> entry = readIssuance(tenant, journeyId)
                .flatMap(section -> section.entry(requestId));
        // Another renewal is withdrawing the ticket, which may still come back: renewing now would lose it.
        if (entry.isPresent() && entry.get().isTicketBeingWithdrawn(clock.instant())) {
            throw new ProblemException(ProblemCode.STEP_NOT_ALLOWED);
        }
        if (!evenIfAddressWorks && entry.isPresent() && entry.get().offerUri().isPresent()
                && clock.instant().isBefore(deliveredAddressExpiry(entry.get()))) {
            throw new ProblemException(ProblemCode.STEP_NOT_ALLOWED);
        }
        return new Renewal(requestId, process.issuanceProcessId(), address, settings.onboarding(), null,
                entry.orElse(null), identity(tenant, journeyId).personRef());
    }

    /** The address the interface was given: the onboarding address in a tenant with tickets, else the offer. */
    private static Instant deliveredAddressExpiry(IssuanceRecord.Entry entry) {
        return entry.onboardingExpiresAt() != null ? entry.onboardingExpiresAt() : entry.offerExpiresAt();
    }

    /**
     * The email the holder verified: the one in the verified {@code EMAIL_VERIFICATION} section and, as the
     * journey's email, in the {@code EMAIL} section. An email section alone is never enough (NFR-2, AC-08):
     * without the verification, or with another address in it, the confirmation is not allowed and nothing is
     * requested.
     */
    private String verifiedEmail(TenantId tenant, UUID journeyId) {
        String emailSection = sessions.read(tenant, journeyId, Section.EMAIL)
                .orElseThrow(EmailNotVerifiedException::new);
        String verificationSection = sessions.read(tenant, journeyId, Section.EMAIL_VERIFICATION)
                .orElseThrow(EmailNotVerifiedException::new);
        try {
            String address = EmailRecord.fromJson(emailSection).address();
            EmailVerificationRecord verification = EmailVerificationRecord.fromJson(verificationSection);
            boolean verified = verification.codeHash() == null && address.equals(verification.pendingEmail());
            if (!verified) {
                log.info("The email of the journey session is not the verified one: confirmation not allowed");
                throw new EmailNotVerifiedException();
            }
            return address;
        } catch (InvalidSectionException e) {
            log.warn("Email of the journey session is invalid at {}", e.field());
            throw new EmailNotVerifiedException();
        }
    }

    /** Outside any transaction. Every failure leaves the journey in progress, with its key, for the next attempt. */
    private IssuanceResult request(TenantId tenant, UUID journeyId, Prepared prepared) {
        try {
            return issuance.issue(tenant, prepared.idempotencyKey(), prepared.request());
        } catch (SystemTokenUnavailableException e) {
            log.warn("No system token of tenant {} to issue for journey {}: {}", tenant, journeyId, e.reason());
            trace(tenant, journeyId, prepared.requestId(), JourneyAuditTrail.IssuanceOutcome.SYSTEM_TOKEN_UNAVAILABLE, null);
            throw new ProblemException(ProblemCode.ISSUANCE_UNAVAILABLE);
        } catch (IssuanceRejectedException e) {
            log.warn("Issuance of journey {} rejected: {}", journeyId, e.reason());
            trace(tenant, journeyId, prepared.requestId(), JourneyAuditTrail.IssuanceOutcome.REJECTED, null);
            throw new ProblemException(ProblemCode.ISSUANCE_REJECTED);
        } catch (IssuanceUnavailableException e) {
            log.warn("Issuance of journey {} unavailable: {}", journeyId, e.reason());
            trace(tenant, journeyId, prepared.requestId(), JourneyAuditTrail.IssuanceOutcome.UNAVAILABLE, null);
            throw new ProblemException(ProblemCode.ISSUANCE_UNAVAILABLE);
        }
    }

    /**
     * Outside any transaction. Any failure, or an offer with too little life left for a ticket that expires
     * before it, gives no ticket: the process the Issuer created stays for the next attempt.
     *
     * @return the ticket, or {@code null} when it was not created
     * @param emailOfAnotherPerson set when the failure is the Wallet Unit Service saying the email is in the account
     *                             of another person
     */
    private OnboardingTicket requestTicket(TenantId tenant, UUID journeyId, Onboarding onboarding, String email,
                                           String personRef, IssuanceResult issued, AtomicBoolean emailOfAnotherPerson) {
        Duration expiresIn = Duration.between(clock.instant(), issued.offerExpiresAt()).minus(TICKET_MARGIN);
        if (expiresIn.compareTo(Duration.ofSeconds(1)) < 0) {
            log.warn("Offer of journey {} has too little life left for an onboarding ticket: not requested", journeyId);
            traceTicket(tenant, journeyId, JourneyAuditTrail.TicketOutcome.FAILED);
            return null;
        }
        try {
            OnboardingTicket ticket = tickets.request(tenant, onboarding.walletUnitServiceUrl(),
                    email, issued.credentialOfferUri(), expiresIn, personRef);
            traceTicket(tenant, journeyId, JourneyAuditTrail.TicketOutcome.CREATED);
            return ticket;
        } catch (OnboardingTicketException e) {
            log.warn("Onboarding ticket of journey {} not created: {}", journeyId, e.reason());
            traceTicket(tenant, journeyId, JourneyAuditTrail.TicketOutcome.FAILED);
            emailOfAnotherPerson.set(e.reason() == OnboardingTicketException.Reason.EMAIL_OF_ANOTHER_PERSON);
            return null;
        }
    }

    /**
     * The holder must write another email: the verification ends as not verified and the verified email is dropped.
     * The request's key is dropped too, because a journey with a key cannot send a code (EC-12); the process at the
     * Issuer stays, so the next confirmation renews its offer instead of issuing again. A failure is logged: the
     * holder gets the conflict anyway. A completed journey cannot send another code, so its session is left as it is.
     */
    private void undoEmailVerification(TenantId tenant, UUID journeyId, String requestId) {
        try {
            transactions.executeWithoutResult(status -> {
                Journey journey = lock(tenant, journeyId);
                if (!journey.isInProgress()) {
                    return;
                }
                sessions.read(tenant, journeyId, Section.EMAIL_VERIFICATION).ifPresent(section -> {
                    EmailVerification verification = EmailVerificationService.fromRecord(
                            EmailVerificationRecord.fromJson(section));
                    sessions.write(tenant, journeyId, Section.EMAIL_VERIFICATION, EmailVerificationService.toRecord(
                            verification.withCodeSpent(clock.instant())).toJson());
                });
                sessions.clear(tenant, journeyId, Section.EMAIL);
                readIssuance(tenant, journeyId).ifPresent(section -> sessions.write(tenant, journeyId,
                        Section.ISSUANCE, section.without(requestId).toJson()));
            });
        } catch (RuntimeException e) {
            log.error("Could not undo the email verification of journey {}", journeyId, e);
        }
    }

    /** Outside any transaction, like the issuance: the journey is not locked while the Issuer and the tickets answer. */
    private Offer renew(TenantId tenant, UUID journeyId, Renewal plan) {
        IssuanceResult renewed = askForNewOffer(tenant, journeyId, plan);
        boolean ticketNeeded = plan.onboarding().enabled();
        AtomicBoolean emailOfAnotherPerson = new AtomicBoolean();
        OnboardingTicket ticket = ticketNeeded
                ? requestTicket(tenant, journeyId, plan.onboarding(), plan.email(), plan.personRef(), renewed,
                        emailOfAnotherPerson) : null;
        Optional<Offer> offer;
        try {
            offer = Objects.requireNonNull(transactions.execute(status ->
                    finishRenewal(tenant, journeyId, plan, renewed, ticketNeeded, ticket)));
        } catch (RuntimeException e) {
            discard(tenant, journeyId, plan, ticket);
            throw e;
        }
        return offer.orElseThrow(
                () -> ticketFailure(tenant, journeyId, plan.requestId(), emailOfAnotherPerson.get()));
    }

    /** Withdraws a new ticket that no entry keeps, so it cannot be redeemed. Best effort: never throws. */
    private void discard(TenantId tenant, UUID journeyId, Renewal plan, OnboardingTicket ticket) {
        if (ticket == null || ticket.ticketId() == null) {
            return;
        }
        try {
            tickets.withdraw(tenant, plan.onboarding().walletUnitServiceUrl(), ticket.ticketId());
        } catch (RuntimeException e) {
            log.warn("Onboarding ticket of journey {} not kept and not withdrawn", journeyId, e);
        }
    }

    private IssuanceResult askForNewOffer(TenantId tenant, UUID journeyId, Renewal plan) {
        try {
            IssuanceResult renewed = issuance.renewOffer(tenant, plan.processId());
            traceRenewal(tenant, journeyId, plan, JourneyAuditTrail.RenewalOutcome.RENEWED);
            return renewed;
        } catch (OfferNotRenewableException _) {
            traceRenewal(tenant, journeyId, plan, JourneyAuditTrail.RenewalOutcome.REQUEST_SAVED);
            saveBecauseNotRenewable(tenant, journeyId, plan);
            // Outside the transaction that saved it, so the answer does not undo it.
            throw new ProblemException(ProblemCode.REQUEST_SAVED);
        } catch (SystemTokenUnavailableException e) {
            log.warn("No system token of tenant {} to renew an offer of journey {}: {}", tenant, journeyId, e.reason());
            traceRenewal(tenant, journeyId, plan, JourneyAuditTrail.RenewalOutcome.UNAVAILABLE);
            throw new ProblemException(ProblemCode.ISSUANCE_UNAVAILABLE);
        } catch (IssuanceRejectedException e) {
            log.warn("Offer renewal of journey {} rejected: {}", journeyId, e.reason());
            traceRenewal(tenant, journeyId, plan, JourneyAuditTrail.RenewalOutcome.REJECTED);
            throw new ProblemException(ProblemCode.ISSUANCE_REJECTED);
        } catch (IssuanceUnavailableException e) {
            log.warn("Offer renewal of journey {} unavailable: {}", journeyId, e.reason());
            traceRenewal(tenant, journeyId, plan, JourneyAuditTrail.RenewalOutcome.UNAVAILABLE);
            throw new ProblemException(ProblemCode.ISSUANCE_UNAVAILABLE);
        }
    }

    /**
     * Second transaction of a new offer. With the ticket, or in a tenant without onboarding, keeps the new offer in
     * the request's entry and, if it is the journey's first offer, completes it. Without a ticket that was needed the
     * new offer is not kept, and the old one, which the Issuer voided, is dropped so the next call can renew again:
     * the journey stays as it was.
     *
     * @return the offer to give, or empty when the ticket was needed and not created
     */
    // Each argument is a different step of the renewal: a record would only rename them.
    @SuppressWarnings("java:S107")
    private Optional<Offer> finishRenewal(TenantId tenant, UUID journeyId, Renewal plan, IssuanceResult renewed,
                                          boolean ticketNeeded, OnboardingTicket ticket) {
        Journey journey = lock(tenant, journeyId);
        if (!journey.isActive()) {
            log.warn("Journey {} closed while its offer was renewed", journeyId);
            throw new ProblemException(ProblemCode.JOURNEY_CLOSED);
        }
        JourneyIssuance process = processOf(tenant, journeyId, plan.requestId())
                .orElseThrow(() -> new ProblemException(ProblemCode.STEP_NOT_ALLOWED));
        if (process.isSaved()) {
            throw new ProblemException(ProblemCode.STEP_NOT_ALLOWED);
        }
        IssuanceRecord section = readIssuance(tenant, journeyId).orElseGet(IssuanceRecord::empty);
        if (plan.isSupersededBy(section.entry(plan.requestId()))) {
            log.info("Offer of journey {} renewed by another call meanwhile", journeyId);
            throw new ProblemException(ProblemCode.STEP_NOT_ALLOWED);
        }
        IssuanceRecord.Entry before = section.entry(plan.requestId())
                .orElseGet(() -> IssuanceRecord.Entry.withKey(UUID.randomUUID(), plan.email()));
        if (ticketNeeded && ticket == null) {
            sessions.write(tenant, journeyId, Section.ISSUANCE, section.with(plan.requestId(),
                    IssuanceRecord.Entry.withKey(before.idempotencyKey(), before.email())).toJson());
            return Optional.empty();
        }
        String onboardingUrl = ticket == null ? null : ticket.onboardingUrl();
        Instant onboardingExpiresAt = ticket == null ? null : ticket.expiresAt();
        sessions.write(tenant, journeyId, Section.ISSUANCE, section.with(plan.requestId(),
                new IssuanceRecord.Entry(before.idempotencyKey(), before.email(), renewed.credentialOfferUri(),
                        renewed.offerExpiresAt(), onboardingUrl, onboardingExpiresAt,
                        ticket == null ? null : ticket.ticketId(), false)).toJson());
        if (journey.isInProgress()) {
            journey.complete(clock.instant());
            if (!journeys.update(tenant, journey, JourneyState.IN_PROGRESS)) {
                throw new ProblemException(ProblemCode.JOURNEY_CLOSED);
            }
            audit(tenant, JourneyAuditTrail.Kind.COMPLETED, journey);
        }
        return Optional.of(new Offer(renewed.credentialOfferUri(), renewed.offerExpiresAt(), onboardingUrl,
                onboardingExpiresAt));
    }

    /**
     * The Issuer says the process is no longer a draft: the request is saved, whether or not the holder saved it.
     * Its offer and onboarding address are deleted, no other issuance is ever asked for it, and a journey still in
     * progress is completed, as with any request that has its process (design.md §3.4 step 5).
     */
    private void saveBecauseNotRenewable(TenantId tenant, UUID journeyId, Renewal plan) {
        transactions.executeWithoutResult(status -> {
            Journey journey = lock(tenant, journeyId);
            if (!journey.isActive()) {
                throw new ProblemException(ProblemCode.JOURNEY_CLOSED);
            }
            markSaved(tenant, journeyId, plan.requestId(), plan.processId(),
                    JourneyAuditTrail.SavedOrigin.OFFER_NOT_RENEWABLE);
            if (journey.isInProgress()) {
                journey.complete(clock.instant());
                if (!journeys.update(tenant, journey, JourneyState.IN_PROGRESS)) {
                    throw new ProblemException(ProblemCode.JOURNEY_CLOSED);
                }
                audit(tenant, JourneyAuditTrail.Kind.COMPLETED, journey);
            }
        });
    }

    /**
     * The holder declares the attestation of a request saved (design.md §3.8, AD-17). The request must be in offer
     * with its offer delivered; it becomes saved in this journey only. Never asks the Issuer and never checks the
     * wallet: a declaration made without saving costs only this journey, because a new one gets the request again.
     * Counts as activity.
     *
     * @throws ProblemException {@code bad_request} for an invalid id; {@code step_not_allowed} for a request that is
     *                          not one of the journey, not in offer, saved already, or without an offer delivered
     */
    public void declareSaved(TenantId tenant, HolderRef holder, String requestId) {
        requireValid(requestId);
        access.requireActive(tenant, holder);
        UUID journeyId = sessions.journeyOf(tenant, holder)
                .orElseThrow(() -> new ProblemException(ProblemCode.JOURNEY_CLOSED));
        transactions.executeWithoutResult(status -> {
            Journey journey = lock(tenant, journeyId);
            if (!journey.isActive()) {
                throw new ProblemException(ProblemCode.JOURNEY_CLOSED);
            }
            JourneyIssuance process = processOf(tenant, journeyId, requestId)
                    .orElseThrow(() -> new ProblemException(ProblemCode.STEP_NOT_ALLOWED));
            boolean delivered = readIssuance(tenant, journeyId).flatMap(section -> section.entry(requestId))
                    .flatMap(IssuanceRecord.Entry::offerUri).isPresent();
            if (process.isSaved() || !delivered) {
                throw new ProblemException(ProblemCode.STEP_NOT_ALLOWED);
            }
            markSaved(tenant, journeyId, requestId, process.issuanceProcessId(),
                    JourneyAuditTrail.SavedOrigin.HOLDER_DECLARED);
        });
    }

    /**
     * Whether the attestation of a request is saved, asking the Issuer while it is not (UX CGCOM, punto 7): the QR
     * asks every few seconds, so the holder does not have to say it. When the Issuer says the wallet accepted it
     * ({@code ISSUED} or {@code VALID}), the request becomes saved as if the holder had declared it. The Issuer is
     * asked outside the journey lock. Counts as activity.
     *
     * <p>What it finds while not saved is reused for {@link #SAVED_CHECK_REUSE}, so a client that asks in a loop does
     * not reach the other services each time.
     *
     * <p>While it is not saved, it also tells whether the onboarding ticket was opened, asking the Wallet Unit
     * Service outside the lock. A 404 before the ticket's own expiry means it was opened (the service deletes the
     * row of an account that already exists); after the expiry it says nothing. Once seen, it is kept in the
     * session. A failure of the Wallet Unit Service only means "not opened": it never breaks this check.
     *
     * @return whether the request is saved and whether its ticket was opened
     * @throws ProblemException {@code bad_request} for an invalid id; {@code step_not_allowed} for a request that is
     *                          not one of the journey or has no process
     */
    public SavedState checkSaved(TenantId tenant, HolderRef holder, String requestId) {
        requireValid(requestId);
        access.requireActive(tenant, holder);
        UUID journeyId = sessions.journeyOf(tenant, holder)
                .orElseThrow(() -> new ProblemException(ProblemCode.JOURNEY_CLOSED));
        JourneyIssuance process = processOf(tenant, journeyId, requestId)
                .orElseThrow(() -> new ProblemException(ProblemCode.STEP_NOT_ALLOWED));
        if (process.isSaved()) {
            return new SavedState(true, false);
        }
        SavedCheck check = new SavedCheck(tenant, journeyId, requestId, ticketOf(tenant, journeyId, requestId));
        // Claimed before asking, so checks that arrive at the same time do not all reach the other services.
        AtomicBoolean claimed = new AtomicBoolean();
        SavedState recent = recentChecks.get(check, key -> {
            claimed.set(true);
            return new SavedState(false, false);
        });
        if (!claimed.get()) {
            return recent;
        }
        SavedState state = askWhetherSaved(tenant, journeyId, process);
        if (!state.saved()) {
            recentChecks.put(check, state);
        }
        return state;
    }

    /** The ticket of the request's current offer; {@code null} with none. Never throws. */
    private UUID ticketOf(TenantId tenant, UUID journeyId, String requestId) {
        try {
            return readIssuance(tenant, journeyId).flatMap(section -> section.entry(requestId))
                    .map(IssuanceRecord.Entry::ticketId).orElse(null);
        } catch (RuntimeException e) {
            log.warn("Could not read the onboarding ticket of journey {}", journeyId, e);
            return null;
        }
    }

    private SavedState askWhetherSaved(TenantId tenant, UUID journeyId, JourneyIssuance process) {
        String requestId = process.requestId();
        boolean accepted = issuance.lifeCycleStatus(tenant, process.issuanceProcessId())
                .map(status -> status.equals("ISSUED") || status.equals("VALID"))
                .orElse(false);
        if (!accepted) {
            return new SavedState(false, ticketOpened(tenant, journeyId, requestId));
        }
        transactions.executeWithoutResult(status -> {
            Journey journey = lock(tenant, journeyId);
            if (!journey.isActive()) {
                throw new ProblemException(ProblemCode.JOURNEY_CLOSED);
            }
            JourneyIssuance current = processOf(tenant, journeyId, requestId)
                    .orElseThrow(() -> new ProblemException(ProblemCode.STEP_NOT_ALLOWED));
            if (!current.isSaved()) {
                markSaved(tenant, journeyId, requestId, current.issuanceProcessId(),
                        JourneyAuditTrail.SavedOrigin.ISSUER_CONFIRMED);
            }
        });
        return new SavedState(true, false);
    }

    /** Whether the request's ticket was opened, remembered or just seen. Outside any transaction; never throws. */
    private boolean ticketOpened(TenantId tenant, UUID journeyId, String requestId) {
        try {
            Optional<IssuanceRecord.Entry> entry = readIssuance(tenant, journeyId)
                    .flatMap(section -> section.entry(requestId));
            if (entry.isEmpty()) {
                return false;
            }
            if (entry.get().ticketOpened()) {
                return true;
            }
            // The portal itself may be making the ticket disappear.
            if (entry.get().isTicketBeingWithdrawn(clock.instant())) {
                return false;
            }
            UUID ticketId = entry.get().ticketId();
            Instant expiresAt = entry.get().onboardingExpiresAt();
            Onboarding onboarding = configs.current(tenant).settings().onboarding();
            if (ticketId == null || expiresAt == null || !onboarding.enabled()
                    || onboarding.walletUnitServiceUrl() == null || onboarding.walletUnitServiceUrl().isBlank()) {
                return false;
            }
            OnboardingTickets.Status seen = tickets.status(tenant, onboarding.walletUnitServiceUrl(), ticketId);
            // GONE alone says nothing after the expiry: the ticket may simply have expired.
            // Nor when a renewal started meanwhile: the portal itself may be withdrawing it.
            if (seen == OnboardingTickets.Status.OPENED) {
                rememberOpened(tenant, journeyId, requestId, ticketId);
                return true;
            }
            return seen == OnboardingTickets.Status.GONE && clock.instant().isBefore(expiresAt)
                    && rememberOpened(tenant, journeyId, requestId, ticketId);
        } catch (OnboardingTicketException e) {
            log.warn("Onboarding ticket of journey {} not checked: {}", journeyId, e.reason());
            return false;
        } catch (RuntimeException e) {
            log.warn("Could not tell whether the onboarding ticket of journey {} was opened", journeyId, e);
            return false;
        }
    }

    /**
     * Keeps in the session that the ticket was opened, if the request still has that ticket. Never throws.
     *
     * @return whether it was kept
     */
    private boolean rememberOpened(TenantId tenant, UUID journeyId, String requestId, UUID ticketId) {
        try {
            return Boolean.TRUE.equals(transactions.execute(status -> {
                Journey journey = lock(tenant, journeyId);
                if (!journey.isActive()) {
                    return false;
                }
                IssuanceRecord section = readIssuance(tenant, journeyId).orElseGet(IssuanceRecord::empty);
                Optional<IssuanceRecord.Entry> current = section.entry(requestId)
                        .filter(entry -> ticketId.equals(entry.ticketId())
                                && !entry.isTicketBeingWithdrawn(clock.instant()));
                current.ifPresent(entry -> sessions.write(tenant, journeyId, Section.ISSUANCE,
                        section.with(requestId, entry.opened()).toJson()));
                return current.isPresent();
            }));
        } catch (RuntimeException e) {
            log.warn("Could not keep that the onboarding ticket of journey {} was opened", journeyId, e);
            return false;
        }
    }

    /** Sets {@code saved_at}, deletes the request's offer and onboarding address, and traces why. Journey locked. */
    private void markSaved(TenantId tenant, UUID journeyId, String requestId, UUID processId,
                           JourneyAuditTrail.SavedOrigin origin) {
        boolean marked = issuances.markSaved(tenant, journeyId, requestId, clock.instant());
        IssuanceRecord section = readIssuance(tenant, journeyId).orElseGet(IssuanceRecord::empty);
        section.entry(requestId).ifPresent(entry -> sessions.write(tenant, journeyId, Section.ISSUANCE,
                section.with(requestId, IssuanceRecord.Entry.withKey(entry.idempotencyKey(), entry.email())).toJson()));
        // Already saved by another call: it was traced then.
        if (marked) {
            trail.append(tenant, new JourneyAuditTrail.RequestSaved(UUID.randomUUID(), journeyId, requestId, processId,
                    origin, clock.instant()));
        }
    }

    private void traceRenewal(TenantId tenant, UUID journeyId, Renewal plan,
                              JourneyAuditTrail.RenewalOutcome outcome) {
        try {
            trail.append(tenant, new JourneyAuditTrail.OfferRenewalRequested(UUID.randomUUID(), journeyId,
                    plan.requestId(), plan.processId(), outcome, clock.instant()));
        } catch (RuntimeException e) {
            log.error("Could not record the offer renewal of journey {}", journeyId, e);
        }
    }

    /**
     * Second transaction. With the ticket, or in a tenant without onboarding, keeps the process and the offer
     * (and the onboarding address) of the request and, if it is the journey's first offer, completes the journey.
     * Without a ticket that was needed, keeps only the process: no offer and no address, and the journey stays as
     * it was (in progress with the email verified, or completed). If a parallel confirmation of the same request
     * recorded its process first, answers with the offer that one stored.
     *
     * @param ticketNeeded whether the tenant uses onboarding tickets
     * @param ticket       {@code null} when the tenant has no onboarding or the ticket was not created
     * @param repeated     set when a parallel confirmation had recorded the process
     * @return the offer to give, or empty when the ticket was needed and not created
     */
    // Each argument is a different step of the issuance: a record would only rename them.
    @SuppressWarnings("java:S107")
    private Optional<Offer> finish(TenantId tenant, UUID journeyId, Prepared prepared, IssuanceResult issued,
                                   boolean ticketNeeded, OnboardingTicket ticket, AtomicBoolean repeated) {
        Journey journey = lock(tenant, journeyId);
        if (!journey.isActive()) {
            // Withdrawn, ended or expired while the Issuer was asked. The process it created stays unused.
            log.warn("Journey {} closed while its issuance was requested", journeyId);
            throw new ProblemException(ProblemCode.JOURNEY_CLOSED);
        }
        boolean recorded = issuances.findByJourney(tenant, journeyId).stream()
                .anyMatch(process -> process.requestId().equals(prepared.requestId()));
        if (recorded) {
            repeated.set(true);
            return Optional.of(storedOffer(tenant, journeyId, prepared.requestId()));
        }
        Instant now = clock.instant();
        issuances.insert(tenant, new JourneyIssuance(journeyId, prepared.requestId(), issued.processId(), now, null));
        if (ticketNeeded && ticket == null) {
            return Optional.empty();
        }
        String onboardingUrl = ticket == null ? null : ticket.onboardingUrl();
        Instant onboardingExpiresAt = ticket == null ? null : ticket.expiresAt();
        IssuanceRecord section = readIssuance(tenant, journeyId).orElseGet(IssuanceRecord::empty);
        sessions.write(tenant, journeyId, Section.ISSUANCE, section.with(prepared.requestId(),
                new IssuanceRecord.Entry(prepared.idempotencyKey(), prepared.request().email(),
                        issued.credentialOfferUri(), issued.offerExpiresAt(), onboardingUrl, onboardingExpiresAt,
                        ticket == null ? null : ticket.ticketId(), false))
                .toJson());
        if (journey.isInProgress()) {
            journey.complete(now);
            if (!journeys.update(tenant, journey, JourneyState.IN_PROGRESS)) {
                throw new ProblemException(ProblemCode.JOURNEY_CLOSED);
            }
            audit(tenant, JourneyAuditTrail.Kind.COMPLETED, journey);
        }
        return Optional.of(new Offer(issued.credentialOfferUri(), issued.offerExpiresAt(), onboardingUrl,
                onboardingExpiresAt));
    }

    private Offer storedOffer(TenantId tenant, UUID journeyId, String requestId) {
        IssuanceRecord.Entry stored = readIssuance(tenant, journeyId).flatMap(section -> section.entry(requestId))
                .orElseThrow(() -> new ProblemException(ProblemCode.ONBOARDING_UNAVAILABLE));
        log.info("The request of journey {} was confirmed by a parallel confirmation: answering with its offer",
                journeyId);
        return new Offer(stored.offerUri().orElseThrow(() -> new ProblemException(ProblemCode.ONBOARDING_UNAVAILABLE)),
                stored.offerExpiresAt(), stored.onboarding().orElse(null), stored.onboardingExpiresAt());
    }

    private Journey lock(TenantId tenant, UUID journeyId) {
        return journeys.findByIdForUpdate(tenant, journeyId)
                .orElseThrow(() -> new ProblemException(ProblemCode.JOURNEY_CLOSED));
    }

    private HolderIdentity identity(TenantId tenant, UUID journeyId) {
        String section = sessions.read(tenant, journeyId, Section.IDENTITY)
                .orElseThrow(() -> new ProblemException(ProblemCode.STEP_NOT_ALLOWED));
        try {
            return HolderIdentity.fromJson(section);
        } catch (InvalidSectionException e) {
            log.warn("Identity of the journey session is invalid at {}", e.field());
            throw new ProblemException(ProblemCode.STEP_NOT_ALLOWED);
        }
    }

    private EntitlementRecord entitlement(TenantId tenant, UUID journeyId) {
        String section = sessions.read(tenant, journeyId, Section.ENTITLEMENT)
                .orElseThrow(() -> new ProblemException(ProblemCode.STEP_NOT_ALLOWED));
        try {
            return EntitlementRecord.fromJson(section);
        } catch (InvalidSectionException e) {
            log.warn("Entitlement of the journey session is invalid at {}", e.field());
            throw new ProblemException(ProblemCode.STEP_NOT_ALLOWED);
        }
    }

    /** A journey that already has an issuance section with something that is not one is not asked again blindly. */
    private Optional<IssuanceRecord> readIssuance(TenantId tenant, UUID journeyId) {
        return sessions.read(tenant, journeyId, Section.ISSUANCE).map(section -> {
            try {
                return IssuanceRecord.fromJson(section);
            } catch (InvalidSectionException e) {
                log.error("Issuance section of the journey session is invalid at {}", e.field());
                throw new ProblemException(ProblemCode.SERVICE_UNAVAILABLE);
            }
        });
    }

    /** ES-04: what the request needs from the tenant's configuration, checked before any system is asked. */
    private ServiceSettings settings(TenantId tenant) {
        ServiceSettings settings = configs.current(tenant).settings();
        boolean noAttestationType = settings.attestationType() == null || settings.attestationType().isBlank();
        boolean onboardingWithoutService = settings.onboarding().enabled()
                && (settings.onboarding().walletUnitServiceUrl() == null
                || settings.onboarding().walletUnitServiceUrl().isBlank());
        if (noAttestationType || settings.dataPlacement().isEmpty() || onboardingWithoutService) {
            log.warn("Portal configuration of tenant {} is incomplete for issuing", tenant);
            throw new ProblemException(ProblemCode.CONFIG_UNAVAILABLE);
        }
        return settings;
    }

    private Map<String, Object> payload(TenantId tenant, ServiceSettings settings, HolderIdentity identity,
                                        Map<String, Object> claims) {
        Map<String, String> fields = new HashMap<>();
        fields.put("given_name", identity.givenName());
        fields.put("family_name", identity.familyName());
        fields.put("personal_identifier", identity.personalIdentifier().value());
        identity.emailIfPresent().ifPresent(address -> fields.put("email", address));
        try {
            return IssuancePayload.build(settings.dataPlacement(), fields, claims);
        } catch (IncompletePlacementException e) {
            log.warn("Data placement of tenant {} for {} cannot fill {}", tenant, settings.attestationType(),
                    e.field());
            throw new ProblemException(ProblemCode.CONFIG_UNAVAILABLE);
        }
    }

    /**
     * The trail of the request to the Issuer never decides its outcome: a failure is logged and the confirmation goes
     * on. Only the confirmation itself needs its event ({@link #accept}).
     */
    private void trace(TenantId tenant, UUID journeyId, String requestId, JourneyAuditTrail.IssuanceOutcome outcome,
                       UUID processId) {
        try {
            trail.append(tenant, new JourneyAuditTrail.IssuanceRequested(UUID.randomUUID(), journeyId, requestId,
                    outcome, Optional.ofNullable(processId), clock.instant()));
        } catch (RuntimeException e) {
            log.error("Could not record the issuance request of journey {}", journeyId, e);
        }
    }

    private void traceTicket(TenantId tenant, UUID journeyId, JourneyAuditTrail.TicketOutcome outcome) {
        try {
            trail.append(tenant, new JourneyAuditTrail.OnboardingTicketRequested(UUID.randomUUID(), journeyId, outcome,
                    clock.instant()));
        } catch (RuntimeException e) {
            log.error("Could not record the onboarding ticket request of journey {}", journeyId, e);
        }
    }

    /** Within the transaction of the change: a trail kept in the database commits with it or undoes it. */
    private void audit(TenantId tenant, JourneyAuditTrail.Kind kind, Journey journey) {
        trail.append(tenant, JourneyAuditTrail.Event.of(kind, journey, clock.instant()));
    }
}
