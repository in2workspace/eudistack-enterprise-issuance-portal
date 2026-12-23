package es.in2.issuanceportal.journey;

import es.in2.issuanceportal.journey.application.port.JourneyAuditTrail;
import es.in2.issuanceportal.shared.tenant.TenantId;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** Keeps the recorded events for assertions, or fails on demand to test that the trail never decides a request. */
public class RecordingJourneyAuditTrail implements JourneyAuditTrail {

    private final List<Event> events = new CopyOnWriteArrayList<>();
    private final List<RequestConfirmed> confirmations = new CopyOnWriteArrayList<>();
    private final List<IssuanceRequested> issuanceRequests = new CopyOnWriteArrayList<>();
    private final List<OfferRenewalRequested> offerRenewals = new CopyOnWriteArrayList<>();
    private final List<RequestSaved> savedRequests = new CopyOnWriteArrayList<>();
    private final List<OnboardingTicketRequested> ticketRequests = new CopyOnWriteArrayList<>();
    private final List<EmailCodeRequested> emailCodeRequests = new CopyOnWriteArrayList<>();
    private final List<EmailCodeChecked> emailCodeChecks = new CopyOnWriteArrayList<>();
    private final List<TenantId> emailCodeCheckTenants = new CopyOnWriteArrayList<>();
    private volatile boolean failing;
    private volatile boolean confirmationsStillWork;

    @Override
    public void append(TenantId tenant, Event event) {
        if (failing) {
            throw new IllegalStateException("audit unavailable");
        }
        events.add(event);
    }

    @Override
    public void append(TenantId tenant, RequestConfirmed event) {
        if (failing && !confirmationsStillWork) {
            throw new IllegalStateException("audit unavailable");
        }
        confirmations.add(event);
    }

    public List<RequestConfirmed> confirmations() {
        return List.copyOf(confirmations);
    }

    @Override
    public void append(TenantId tenant, IssuanceRequested event) {
        if (failing) {
            throw new IllegalStateException("audit unavailable");
        }
        issuanceRequests.add(event);
    }

    @Override
    public void append(TenantId tenant, RequestSaved event) {
        if (failing) {
            throw new IllegalStateException("audit unavailable");
        }
        savedRequests.add(event);
    }

    public List<RequestSaved> savedRequests() {
        return List.copyOf(savedRequests);
    }

    @Override
    public void append(TenantId tenant, OfferRenewalRequested event) {
        if (failing) {
            throw new IllegalStateException("audit unavailable");
        }
        offerRenewals.add(event);
    }

    public List<OfferRenewalRequested> offerRenewals() {
        return List.copyOf(offerRenewals);
    }

    @Override
    public void append(TenantId tenant, OnboardingTicketRequested event) {
        if (failing) {
            throw new IllegalStateException("audit unavailable");
        }
        ticketRequests.add(event);
    }

    @Override
    public void append(TenantId tenant, EmailCodeRequested event) {
        if (failing) {
            throw new IllegalStateException("audit unavailable");
        }
        emailCodeRequests.add(event);
    }

    @Override
    public void append(TenantId tenant, EmailCodeChecked event) {
        if (failing) {
            throw new IllegalStateException("audit unavailable");
        }
        emailCodeChecks.add(event);
        emailCodeCheckTenants.add(tenant);
    }

    public List<EmailCodeChecked> emailCodeChecks() {
        return List.copyOf(emailCodeChecks);
    }

    /** The tenant each check was recorded under, in the order of {@link #emailCodeChecks()}. */
    public List<TenantId> emailCodeCheckTenants() {
        return List.copyOf(emailCodeCheckTenants);
    }

    public List<EmailCodeRequested> emailCodeRequests() {
        return List.copyOf(emailCodeRequests);
    }

    public List<OnboardingTicketRequested> ticketRequests() {
        return List.copyOf(ticketRequests);
    }

    public List<IssuanceRequested> issuanceRequests() {
        return List.copyOf(issuanceRequests);
    }

    public List<Event> events() {
        return List.copyOf(events);
    }

    public void failFromNowOn() {
        failing = true;
    }

    /** Fails with every event but the holder's confirmation, which has to be recorded for the issuance to go on. */
    public void failFromNowOnButConfirmations() {
        confirmationsStillWork = true;
        failing = true;
    }
}
