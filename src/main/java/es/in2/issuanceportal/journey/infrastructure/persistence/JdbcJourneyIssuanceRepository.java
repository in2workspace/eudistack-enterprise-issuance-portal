package es.in2.issuanceportal.journey.infrastructure.persistence;

import es.in2.issuanceportal.journey.application.port.JourneyIssuanceRepository;
import es.in2.issuanceportal.journey.domain.JourneyIssuance;
import es.in2.issuanceportal.shared.tenant.TenantId;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * {@code journey_issuance} in the tenant's schema.
 *
 * <p>Every method runs in a transaction, the caller's or its own: the platform SDK assumes the tenant's role and
 * search_path only inside one, and outside it PostgreSQL refuses the tenant's tables. Some callers read or write
 * without a transaction of their own (JourneyViewService, SavedRequestsService, IssuanceService); here they get a
 * transaction per call, the same atomicity they had in autocommit (EUD-381, tasks.md notes).
 */
@Repository
@Transactional
class JdbcJourneyIssuanceRepository implements JourneyIssuanceRepository {

    /** Table of the tenant's schema, found through the transaction's search_path. */
    private static final String TABLE = "journey_issuance";

    private static final String JOURNEY = "journey";

    private static final RowMapper<JourneyIssuance> ROW = (rs, row) -> {
        Timestamp savedAt = rs.getTimestamp("saved_at");
        return new JourneyIssuance(rs.getObject("journey_id", UUID.class), rs.getString("request_id"),
                rs.getObject("issuance_process_id", UUID.class), rs.getTimestamp("created_at").toInstant(),
                savedAt == null ? null : savedAt.toInstant());
    };

    private final JdbcClient jdbc;

    JdbcJourneyIssuanceRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    // java:S2077 false positive: the table is a constant; every value is bound.
    @SuppressWarnings("java:S2077")
    public void insert(TenantId tenant, JourneyIssuance issuance) {
        jdbc.sql("INSERT INTO " + TABLE + " (journey_id, request_id, issuance_process_id, created_at, saved_at) "
                        + "VALUES (:journey, :request, :process, :createdAt, :savedAt)")
                .param(JOURNEY, issuance.journeyId())
                .param("request", issuance.requestId())
                .param("process", issuance.issuanceProcessId())
                .param("createdAt", Timestamp.from(issuance.createdAt()))
                .param("savedAt", issuance.savedAtIfSaved().map(Timestamp::from).orElse(null))
                .update();
    }

    @Override
    // java:S2077 false positive: the table is a constant; every value is bound.
    @SuppressWarnings("java:S2077")
    public boolean markSaved(TenantId tenant, UUID journeyId, String requestId, Instant savedAt) {
        return jdbc.sql("UPDATE " + TABLE + " SET saved_at = :savedAt WHERE journey_id = :journey "
                        + "AND request_id = :request AND saved_at IS NULL")
                .param("savedAt", Timestamp.from(savedAt))
                .param(JOURNEY, journeyId)
                .param("request", requestId)
                .update() == 1;
    }

    @Override
    // java:S2077 false positive: the table is a constant; every value is bound.
    @SuppressWarnings("java:S2077")
    public List<JourneyIssuance> findByJourney(TenantId tenant, UUID journeyId) {
        return jdbc.sql("SELECT journey_id, request_id, issuance_process_id, created_at, saved_at FROM " + TABLE
                        + " WHERE journey_id = :journey ORDER BY created_at, request_id")
                .param(JOURNEY, journeyId)
                .query(ROW)
                .list();
    }

}
