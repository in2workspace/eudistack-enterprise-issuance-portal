package es.in2.issuanceportal.session.infrastructure.persistence;

import es.in2.issuanceportal.session.api.HolderAlreadyHasJourneyException;
import es.in2.issuanceportal.session.api.HolderRef;
import es.in2.issuanceportal.session.api.JourneySessions;
import es.in2.issuanceportal.session.api.Section;
import es.in2.issuanceportal.session.application.port.PersonalDataCipher;
import es.in2.issuanceportal.shared.error.ProblemCode;
import es.in2.issuanceportal.shared.error.ProblemException;
import es.in2.issuanceportal.shared.tenant.TenantId;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * {@code journey_session} in the tenant's schema. Every section is encrypted with the journey and the
 * section as context, so a value copied to another row or column cannot be decrypted.
 *
 * <p>Every statement runs in a transaction, the caller's or its own: the platform SDK assumes the tenant's role and
 * search_path only inside one, and outside it PostgreSQL refuses the tenant's tables. Some callers read or write
 * without a transaction of their own (JourneyViewService, SavedRequestsService, IssuanceService); here they get a
 * transaction per statement, the same atomicity they had in autocommit (EUD-381, tasks.md notes).
 *
 * <p>Encryption and decryption run outside that transaction: a key the cache does not hold is a remote call to KMS,
 * and a pooled connection must not wait on it. A caller with its own transaction still holds its connection then.
 */
// "UPDATE " is written in each statement (write, clear), as in JdbcJourneyRepository: each statement carries
// its own java:S2077 false-positive suppression, so the duplicate literal is accepted.
@SuppressWarnings("java:S1192")
@Component
class JdbcJourneySessions implements JourneySessions {

    /** Table of the tenant's schema, found through the transaction's search_path. */
    private static final String TABLE = "journey_session";

    private final JdbcClient jdbc;
    private final PersonalDataCipher cipher;
    private final TransactionTemplate transaction;

    JdbcJourneySessions(JdbcClient jdbc, PersonalDataCipher cipher, PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.cipher = cipher;
        this.transaction = new TransactionTemplate(transactionManager);
    }

    @Override
    // java:S2077 false positive: the table is a constant and the column, if any, from the
    // closed Section switch; every value is bound.
    @SuppressWarnings("java:S2077")
    public void open(TenantId tenant, HolderRef holder, UUID journeyId) {
        try {
            inTransaction(() -> jdbc.sql("INSERT INTO " + TABLE + " (journey_id, holder_ref) VALUES (:journey, :holder)")
                    .param("journey", journeyId)
                    .param("holder", holder.value())
                    .update());
        } catch (DuplicateKeyException e) {
            throw new HolderAlreadyHasJourneyException(e);
        }
    }

    @Override
    // java:S2077 false positive: the table is a constant and the column, if any, from the
    // closed Section switch; every value is bound.
    @SuppressWarnings("java:S2077")
    public Optional<UUID> journeyOf(TenantId tenant, HolderRef holder) {
        return inTransaction(() -> jdbc.sql("SELECT journey_id FROM " + TABLE + " WHERE holder_ref = :holder")
                .param("holder", holder.value())
                .query(UUID.class)
                .optional());
    }

    @Override
    // java:S2077 false positive: the table is a constant and the column, if any, from the
    // closed Section switch; every value is bound.
    @SuppressWarnings("java:S2077")
    public Optional<String> read(TenantId tenant, UUID journeyId, Section section) {
        Optional<byte[]> stored = inTransaction(() -> jdbc.sql(
                        "SELECT " + column(section) + " FROM " + TABLE + " WHERE journey_id = :journey")
                .param("journey", journeyId)
                .query((rs, row) -> Optional.ofNullable(rs.getBytes(1)))
                .optional())
                .orElseThrow(() -> new ProblemException(ProblemCode.JOURNEY_CLOSED));
        return stored.map(sealed -> new String(cipher.decrypt(sealed, context(journeyId, section)), StandardCharsets.UTF_8));
    }

    @Override
    // java:S2077 false positive: the table is a constant and the column, if any, from the
    // closed Section switch; every value is bound.
    @SuppressWarnings("java:S2077")
    public void write(TenantId tenant, UUID journeyId, Section section, String content) {
        byte[] sealed = cipher.encrypt(content.getBytes(StandardCharsets.UTF_8), context(journeyId, section));
        int updated = inTransaction(() -> jdbc.sql(
                        "UPDATE " + TABLE + " SET " + column(section) + " = :value WHERE journey_id = :journey")
                .param("value", sealed)
                .param("journey", journeyId)
                .update());
        if (updated == 0) {
            throw new ProblemException(ProblemCode.JOURNEY_CLOSED);
        }
    }

    @Override
    // java:S2077 false positive, as in write and read: the table is a constant and the
    // column from the closed Section switch; the only value is bound.
    @SuppressWarnings("java:S2077")
    public void clear(TenantId tenant, UUID journeyId, Section section) {
        int updated = inTransaction(() -> jdbc.sql(
                        "UPDATE " + TABLE + " SET " + column(section) + " = NULL WHERE journey_id = :journey")
                .param("journey", journeyId)
                .update());
        if (updated == 0) {
            throw new ProblemException(ProblemCode.JOURNEY_CLOSED);
        }
    }

    @Override
    public void close(TenantId tenant, UUID journeyId) {
        inTransaction(() -> jdbc.sql("DELETE FROM " + TABLE + " WHERE journey_id = :journey")
                .param("journey", journeyId)
                .update());
    }

    /** The statement in the caller's transaction, or in its own when there is none. */
    private <T> T inTransaction(Supplier<T> statement) {
        return transaction.execute(status -> statement.get());
    }

    /** Column names come from this switch only, never from input. */
    private static String column(Section section) {
        return switch (section) {
            case IDENTITY -> "identity";
            case ENTITLEMENT -> "entitlement";
            case ISSUANCE -> "issuance";
            case EMAIL -> "email";
            case EMAIL_VERIFICATION -> "email_verification";
        };
    }

    private static byte[] context(UUID journeyId, Section section) {
        return (journeyId + "/" + section.name()).getBytes(StandardCharsets.UTF_8);
    }
}
