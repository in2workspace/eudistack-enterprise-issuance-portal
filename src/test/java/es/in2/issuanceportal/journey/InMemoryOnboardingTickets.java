package es.in2.issuanceportal.journey;

import es.in2.issuanceportal.journey.application.port.OnboardingTicket;
import es.in2.issuanceportal.journey.application.port.OnboardingTicketException;
import es.in2.issuanceportal.journey.application.port.OnboardingTickets;
import es.in2.issuanceportal.shared.tenant.TenantId;

import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * An {@link OnboardingTickets} for the tests of the use cases that ask for a ticket. Each call gets a new
 * ticket, with its id, that lasts what was asked, unless the service was told to fail. It also answers the status and
 * the withdrawal of the tickets it created, as the Wallet Unit Service does: a ticket that was opened, withdrawn or
 * has expired answers 404 to a status and to a withdrawal, except that a withdrawal of an opened one answers 409.
 * Safe to call from several threads.
 */
public final class InMemoryOnboardingTickets implements OnboardingTickets {

    /** One call to {@link #request}. */
    public record Call(TenantId tenant, String walletUnitServiceUrl, String email, String credentialOffer,
                       Duration expiresIn, String personRef) {
    }

    /** One call to {@link #emailAvailable}. */
    public record EmailCheck(TenantId tenant, String walletUnitServiceUrl, String email, String personRef) {
    }

    /** One ticket the service created. */
    private static final class Held {
        private final java.time.Instant expiresAt;
        private boolean opened;
        private boolean deletedOnOpen;
        private boolean withdrawn;

        private Held(java.time.Instant expiresAt) {
            this.expiresAt = expiresAt;
        }
    }

    private final Clock clock;
    private final List<Call> calls = new ArrayList<>();
    private final Map<UUID, Held> held = new HashMap<>();
    private final List<UUID> statusCalls = new ArrayList<>();
    private final List<UUID> withdrawCalls = new ArrayList<>();
    private OnboardingTicketException.Reason failure;
    private OnboardingTicketException.Reason statusFailure;
    private OnboardingTicketException.Reason withdrawFailure;
    private OnboardingTicketException.Reason emailCheckFailure;
    private boolean emailAvailable = true;
    private final List<EmailCheck> emailChecks = new ArrayList<>();
    private RuntimeException withdrawError;
    private Runnable beforeWithdrawal;
    private boolean askedInTransaction;

    public InMemoryOnboardingTickets(Clock clock) {
        this.clock = clock;
    }

    /** From now on, {@link #request} fails with this reason. */
    public synchronized void failWith(OnboardingTicketException.Reason reason) {
        this.failure = reason;
    }

    /** Forgets the calls and any failure, for a test that shares the service with others. */
    public synchronized void reset() {
        calls.clear();
        held.clear();
        statusCalls.clear();
        withdrawCalls.clear();
        failure = null;
        statusFailure = null;
        withdrawFailure = null;
        emailCheckFailure = null;
        emailAvailable = true;
        emailChecks.clear();
        withdrawError = null;
        beforeWithdrawal = null;
        askedInTransaction = false;
    }

    /** Runs the action once, inside the next {@link #withdraw} and before it answers. */
    public synchronized void beforeWithdrawal(Runnable action) {
        this.beforeWithdrawal = action;
    }

    /** From now on, {@link #request} answers again. */
    public synchronized void recover() {
        this.failure = null;
    }

    /** From now on, {@link #status} fails with this reason ({@code null}: answers again). */
    public synchronized void failStatusWith(OnboardingTicketException.Reason reason) {
        this.statusFailure = reason;
    }

    /** From now on, {@link #withdraw} fails with this reason ({@code null}: answers again). */
    public synchronized void failWithdrawalWith(OnboardingTicketException.Reason reason) {
        this.withdrawFailure = reason;
    }

    /** From now on, {@link #emailAvailable} answers this. */
    public synchronized void answerEmailAvailable(boolean available) {
        this.emailAvailable = available;
    }

    /** From now on, {@link #emailAvailable} fails with this reason ({@code null}: answers again). */
    public synchronized void failEmailCheckWith(OnboardingTicketException.Reason reason) {
        this.emailCheckFailure = reason;
    }

    /** From now on, {@link #withdraw} throws this, as an error the adapter does not map. */
    public synchronized void breakWithdrawalWith(RuntimeException error) {
        this.withdrawError = error;
    }

    /** The holder opened the ticket and the wallet kept it: it answers {@code opened} until it expires. */
    public synchronized void open(UUID ticketId) {
        held.get(ticketId).opened = true;
    }

    /** The holder opened the ticket of an account that already exists: the service deleted it, so it is a 404. */
    public synchronized void openAndDelete(UUID ticketId) {
        Held ticket = held.get(ticketId);
        ticket.opened = true;
        ticket.deletedOnOpen = true;
    }

    /** The id of the ticket the service created last. */
    public synchronized UUID lastTicketId() {
        return new ArrayList<>(held.keySet()).stream().filter(id -> held.get(id).expiresAt != null)
                .max(java.util.Comparator.comparing(id -> held.get(id).expiresAt)).orElseThrow();
    }

    @Override
    public synchronized OnboardingTicket request(TenantId tenant, String walletUnitServiceUrl, String email,
                                                 String credentialOffer, Duration expiresIn, String personRef) {
        askedInTransaction |= TransactionSynchronizationManager.isActualTransactionActive();
        calls.add(new Call(tenant, walletUnitServiceUrl, email, credentialOffer, expiresIn, personRef));
        if (failure != null) {
            throw new OnboardingTicketException(failure);
        }
        UUID id = UUID.randomUUID();
        java.time.Instant expiresAt = clock.instant().plus(expiresIn);
        held.put(id, new Held(expiresAt));
        return new OnboardingTicket("https://" + tenant.value() + ".wallet.test/t/ticket-" + calls.size(), expiresAt,
                id);
    }

    @Override
    public synchronized boolean emailAvailable(TenantId tenant, String walletUnitServiceUrl, String email,
                                               String personRef) {
        askedInTransaction |= TransactionSynchronizationManager.isActualTransactionActive();
        emailChecks.add(new EmailCheck(tenant, walletUnitServiceUrl, email, personRef));
        if (emailCheckFailure != null) {
            throw new OnboardingTicketException(emailCheckFailure);
        }
        return emailAvailable;
    }

    public synchronized List<EmailCheck> emailChecks() {
        return List.copyOf(emailChecks);
    }

    @Override
    public synchronized Status status(TenantId tenant, String walletUnitServiceUrl, UUID ticketId) {
        askedInTransaction |= TransactionSynchronizationManager.isActualTransactionActive();
        statusCalls.add(ticketId);
        if (statusFailure != null) {
            throw new OnboardingTicketException(statusFailure);
        }
        Held ticket = held.get(ticketId);
        if (ticket == null || ticket.withdrawn || ticket.deletedOnOpen
                || (!ticket.opened && !clock.instant().isBefore(ticket.expiresAt))) {
            return Status.GONE;
        }
        return ticket.opened ? Status.OPENED : Status.PENDING;
    }

    @Override
    public synchronized Withdrawal withdraw(TenantId tenant, String walletUnitServiceUrl, UUID ticketId) {
        askedInTransaction |= TransactionSynchronizationManager.isActualTransactionActive();
        withdrawCalls.add(ticketId);
        Runnable action = beforeWithdrawal;
        beforeWithdrawal = null;
        if (action != null) {
            action.run();
        }
        if (withdrawError != null) {
            throw withdrawError;
        }
        if (withdrawFailure != null) {
            throw new OnboardingTicketException(withdrawFailure);
        }
        Held ticket = held.get(ticketId);
        if (ticket == null || ticket.withdrawn || ticket.deletedOnOpen) {
            return Withdrawal.GONE;
        }
        if (ticket.opened) {
            return Withdrawal.OPENED;
        }
        if (!clock.instant().isBefore(ticket.expiresAt)) {
            return Withdrawal.GONE;
        }
        ticket.withdrawn = true;
        return Withdrawal.WITHDRAWN;
    }

    public synchronized List<UUID> statusCalls() {
        return List.copyOf(statusCalls);
    }

    public synchronized List<UUID> withdrawCalls() {
        return List.copyOf(withdrawCalls);
    }

    public synchronized List<Call> calls() {
        return List.copyOf(calls);
    }

    /** Whether any call arrived with a database transaction open on its thread. */
    public synchronized boolean askedInTransaction() {
        return askedInTransaction;
    }
}
