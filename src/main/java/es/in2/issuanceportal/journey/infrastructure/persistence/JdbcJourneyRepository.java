package es.in2.issuanceportal.journey.infrastructure.persistence;

import es.in2.issuanceportal.journey.application.port.JourneyRepository;
import es.in2.issuanceportal.journey.domain.Journey;
import es.in2.issuanceportal.journey.domain.JourneyState;
import es.in2.issuanceportal.journey.domain.JourneyStep;
import es.in2.issuanceportal.journey.domain.WithdrawalReason;
import es.in2.issuanceportal.shared.tenant.TenantId;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * {@code journey} in the tenant's schema.
 *
 * <p>Every method runs in a transaction, the caller's or its own: the platform SDK assumes the tenant's role and
 * search_path only inside one, and outside it PostgreSQL refuses the tenant's tables. Some callers read or write
 * without a transaction of their own (JourneyViewService, SavedRequestsService, IssuanceService); here they get a
 * transaction per call, the same atomicity they had in autocommit (EUD-381, tasks.md notes).
 */
@Repository
@Transactional
class JdbcJourneyRepository implements JourneyRepository {

    /** Tables of the tenant's schema, found through the transaction's search_path. */
    private static final String JOURNEY = "journey";
    private static final String SESSION = "journey_session";

    /** Column and parameter names, used by the row mapper and both writes. */
    private static final String ID = "id";
    private static final String STATE = "state";
    private static final String STEP = "step";
    private static final String CUTOFF = "cutoff";

    private static final String COLUMNS =
            "id, state, step, withdrawal_reason, identification_method, created_at, completed_at, last_activity, ended_at";

    private static final RowMapper<Journey> ROW = (rs, row) -> {
        String reason = rs.getString("withdrawal_reason");
        Timestamp completedAt = rs.getTimestamp("completed_at");
        Timestamp endedAt = rs.getTimestamp("ended_at");
        return Journey.restore(
                rs.getObject(ID, UUID.class),
                JourneyState.fromCode(rs.getString(STATE)),
                JourneyStep.fromCode(rs.getString(STEP)),
                reason == null ? null : WithdrawalReason.fromCode(reason),
                rs.getString("identification_method"),
                rs.getTimestamp("created_at").toInstant(),
                completedAt == null ? null : completedAt.toInstant(),
                rs.getTimestamp("last_activity").toInstant(),
                endedAt == null ? null : endedAt.toInstant());
    };

    private final JdbcClient jdbc;

    JdbcJourneyRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void insert(TenantId tenant, Journey journey) {
        jdbc.sql("INSERT INTO " + JOURNEY + " (id, state, step, identification_method, created_at, last_activity) "
                        + "VALUES (:id, :state, :step, :method, :createdAt, :lastActivity)")
                .param(ID, journey.id())
                .param(STATE, journey.state().code())
                .param(STEP, journey.step().code())
                .param("method", journey.identificationMethod().orElse(null))
                .param("createdAt", Timestamp.from(journey.createdAt()))
                .param("lastActivity", Timestamp.from(journey.lastActivity()))
                .update();
    }

    @Override
    // "UPDATE " is kept written in each statement: the statements are reviewed as a whole for the tenant schema
    // they are built with (java:S2077, false positive), and extracting the keyword rewrites them and reopens it.
    @SuppressWarnings("java:S1192")
    public boolean update(TenantId tenant, Journey journey, JourneyState readInState) {
        return jdbc.sql("UPDATE " + JOURNEY + " SET state = :state, step = :step, withdrawal_reason = :reason, "
                        + "last_activity = :lastActivity, completed_at = :completedAt, ended_at = :endedAt "
                        + "WHERE id = :id AND state = :readInState")
                .param(STATE, journey.state().code())
                .param(STEP, journey.step().code())
                .param("reason", journey.withdrawalReason().map(WithdrawalReason::code).orElse(null))
                .param("lastActivity", Timestamp.from(journey.lastActivity()))
                .param("completedAt", journey.completedAt().map(Timestamp::from).orElse(null))
                .param("endedAt", journey.endedAt().map(Timestamp::from).orElse(null))
                .param(ID, journey.id())
                .param("readInState", readInState.code())
                .update() == 1;
    }

    @Override
    public Optional<Journey> findById(TenantId tenant, UUID id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM " + JOURNEY + " WHERE id = :id")
                .param(ID, id)
                .query(ROW)
                .optional();
    }

    @Override
    public Optional<Journey> findByIdForUpdate(TenantId tenant, UUID id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM " + JOURNEY + " WHERE id = :id FOR UPDATE")
                .param(ID, id)
                .query(ROW)
                .optional();
    }

    @Override
    public List<UUID> findExpiryCandidates(TenantId tenant, Instant cutoff, UUID afterId, int limit) {
        // Starts from journey_session, which only holds open journeys, and looks each one up by key.
        // <= matches Journey.isInactive: a journey exactly at the limit is already inactive.
        return jdbc.sql("SELECT s.journey_id FROM " + SESSION + " s JOIN " + JOURNEY
                        + " j ON j.id = s.journey_id WHERE (j.ended_at IS NOT NULL OR j.last_activity <= :cutoff)"
                        + " AND s.journey_id > :afterId ORDER BY s.journey_id LIMIT :limit")
                .param(CUTOFF, Timestamp.from(cutoff))
                .param("afterId", afterId)
                .param("limit", limit)
                .query(UUID.class)
                .list();
    }

    @Override
    // "UPDATE " is kept written in each statement: the statements are reviewed as a whole for the tenant schema
    // they are built with (java:S2077, false positive), and extracting the keyword rewrites them and reopens it.
    @SuppressWarnings("java:S1192")
    public boolean updateIfInactive(TenantId tenant, Journey journey, JourneyState readInState, Instant cutoff) {
        return jdbc.sql("UPDATE " + JOURNEY + " SET state = :state, step = :step, withdrawal_reason = :reason, "
                        + "ended_at = :endedAt WHERE id = :id AND state = :readIn AND ended_at IS NULL "
                        + "AND last_activity <= :cutoff")
                .param(STATE, journey.state().code())
                .param(STEP, journey.step().code())
                .param("reason", journey.withdrawalReason().map(WithdrawalReason::code).orElse(null))
                .param("endedAt", journey.endedAt().map(Timestamp::from).orElse(null))
                .param(ID, journey.id())
                .param("readIn", readInState.code())
                .param(CUTOFF, Timestamp.from(cutoff))
                .update() == 1;
    }

    @Override
    public boolean deleteSessionIfClosedOrInactive(TenantId tenant, UUID journeyId, Instant cutoff) {
        return jdbc.sql("DELETE FROM " + SESSION + " s USING " + JOURNEY + " j "
                        + "WHERE s.journey_id = :id AND j.id = s.journey_id "
                        + "AND (j.ended_at IS NOT NULL OR j.last_activity <= :cutoff)")
                .param(ID, journeyId)
                .param(CUTOFF, Timestamp.from(cutoff))
                .update() > 0;
    }


}
