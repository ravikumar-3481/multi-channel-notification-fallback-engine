package io.github.notificationengine.repository;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.notificationengine.domain.Channel;
import io.github.notificationengine.domain.Notification;
import io.github.notificationengine.domain.NotificationStatus;
import io.github.notificationengine.domain.Priority;
import io.github.notificationengine.domain.ResolvedStep;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.List;
import java.util.Optional;

@Repository
public class NotificationRepository {

    private static final TypeReference<List<ResolvedStep>> PLAN_TYPE = new TypeReference<>() { };
    private static final String ACTIVE_STATUSES = "('QUEUED', 'AWAITING_RECEIPT')";

    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final RowMapper<Notification> rowMapper = this::mapRow;

    public NotificationRepository(NamedParameterJdbcTemplate jdbc, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
    }

    public void insert(Notification n) {
        String sql = """
                INSERT INTO notifications (
                    id, idempotency_key, request_hash, recipient_id, template_key, policy_key,
                    policy_version, priority, status, plan_json, current_step_index,
                    attempts_on_current_step, next_run_at, expires_at, created_at, updated_at,
                    completed_at, locked_by, locked_until, winning_channel, winning_attempt_id,
                    failure_code, failure_message
                ) VALUES (
                    :id, :idempotencyKey, :requestHash, :recipientId, :templateKey, :policyKey,
                    :policyVersion, :priority, :status, :planJson, :currentStepIndex,
                    :attemptsOnCurrentStep, :nextRunAt, :expiresAt, :createdAt, :updatedAt,
                    :completedAt, :lockedBy, :lockedUntil, :winningChannel, :winningAttemptId,
                    :failureCode, :failureMessage
                )
                """;
        jdbc.update(sql, toParams(n));
    }

    /**
     * Persists mutable workflow state. Callers must hold the notification row lock and must
     * have verified lease ownership for worker-driven transitions.
     */
    public void update(Notification n) {
        String sql = """
                UPDATE notifications SET
                    status = :status,
                    current_step_index = :currentStepIndex,
                    attempts_on_current_step = :attemptsOnCurrentStep,
                    next_run_at = :nextRunAt,
                    updated_at = :updatedAt,
                    completed_at = :completedAt,
                    locked_by = :lockedBy,
                    locked_until = :lockedUntil,
                    winning_channel = :winningChannel,
                    winning_attempt_id = :winningAttemptId,
                    failure_code = :failureCode,
                    failure_message = :failureMessage
                WHERE id = :id
                """;
        jdbc.update(sql, toParams(n));
    }

    public Optional<Notification> findById(String id) {
        return jdbc.query("SELECT * FROM notifications WHERE id = :id",
                new MapSqlParameterSource("id", id), rowMapper).stream().findFirst();
    }

    public Optional<Notification> findByIdForUpdate(String id) {
        return jdbc.query("SELECT * FROM notifications WHERE id = :id FOR UPDATE",
                new MapSqlParameterSource("id", id), rowMapper).stream().findFirst();
    }

    public Optional<Notification> findByIdempotencyKey(String idempotencyKey) {
        return jdbc.query("SELECT * FROM notifications WHERE idempotency_key = :key",
                new MapSqlParameterSource("key", idempotencyKey), rowMapper).stream().findFirst();
    }

    public List<String> findDueCandidateIds(java.time.Instant now, int limit) {
        String sql = "SELECT id FROM notifications "
                + "WHERE status IN " + ACTIVE_STATUSES + " "
                + "AND next_run_at <= :now "
                + "AND (locked_until IS NULL OR locked_until <= :now) "
                + "ORDER BY next_run_at ASC LIMIT :limit";
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("now", JdbcSupport.toDb(now), Types.TIMESTAMP_WITH_TIMEZONE)
                .addValue("limit", limit);
        return jdbc.queryForList(sql, params, String.class);
    }

    /**
     * Atomically leases one due notification. Returns 1 when this caller won the lease,
     * 0 when another worker claimed it first or it is no longer due.
     */
    public int tryClaim(String id, String leaseToken, java.time.Instant now, java.time.Instant leaseUntil) {
        String sql = "UPDATE notifications SET locked_by = :token, locked_until = :leaseUntil "
                + "WHERE id = :id AND status IN " + ACTIVE_STATUSES + " "
                + "AND next_run_at <= :now "
                + "AND (locked_until IS NULL OR locked_until <= :now)";
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("token", leaseToken)
                .addValue("leaseUntil", JdbcSupport.toDb(leaseUntil), Types.TIMESTAMP_WITH_TIMEZONE)
                .addValue("id", id)
                .addValue("now", JdbcSupport.toDb(now), Types.TIMESTAMP_WITH_TIMEZONE);
        return jdbc.update(sql, params);
    }

    public List<Notification> findByLeaseToken(String leaseToken) {
        return jdbc.query("SELECT * FROM notifications WHERE locked_by = :token ORDER BY next_run_at ASC, id ASC",
                new MapSqlParameterSource("token", leaseToken), rowMapper);
    }

    public List<Notification> search(NotificationStatus status, String recipientId, int limit, int offset) {
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("limit", limit)
                .addValue("offset", offset);
        String where = buildWhere(status, recipientId, params);
        return jdbc.query("SELECT * FROM notifications" + where
                        + " ORDER BY created_at DESC, id DESC LIMIT :limit OFFSET :offset",
                params, rowMapper);
    }

    public long count(NotificationStatus status, String recipientId) {
        MapSqlParameterSource params = new MapSqlParameterSource();
        String where = buildWhere(status, recipientId, params);
        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM notifications" + where, params, Long.class);
        return count == null ? 0L : count;
    }

    private String buildWhere(NotificationStatus status, String recipientId, MapSqlParameterSource params) {
        StringBuilder where = new StringBuilder(" WHERE 1 = 1");
        if (status != null) {
            where.append(" AND status = :status");
            params.addValue("status", status.name());
        }
        if (recipientId != null && !recipientId.isBlank()) {
            where.append(" AND recipient_id = :recipientId");
            params.addValue("recipientId", recipientId);
        }
        return where.toString();
    }

    private MapSqlParameterSource toParams(Notification n) {
        MapSqlParameterSource p = new MapSqlParameterSource();
        p.addValue("id", n.getId());
        p.addValue("idempotencyKey", n.getIdempotencyKey());
        p.addValue("requestHash", n.getRequestHash());
        p.addValue("recipientId", n.getRecipientId());
        p.addValue("templateKey", n.getTemplateKey());
        p.addValue("policyKey", n.getPolicyKey());
        p.addValue("policyVersion", n.getPolicyVersion());
        p.addValue("priority", n.getPriority().name());
        p.addValue("status", n.getStatus().name());
        p.addValue("planJson", writePlan(n.getPlan()));
        p.addValue("currentStepIndex", n.getCurrentStepIndex());
        p.addValue("attemptsOnCurrentStep", n.getAttemptsOnCurrentStep());
        p.addValue("nextRunAt", JdbcSupport.toDb(n.getNextRunAt()), Types.TIMESTAMP_WITH_TIMEZONE);
        p.addValue("expiresAt", JdbcSupport.toDb(n.getExpiresAt()), Types.TIMESTAMP_WITH_TIMEZONE);
        p.addValue("createdAt", JdbcSupport.toDb(n.getCreatedAt()), Types.TIMESTAMP_WITH_TIMEZONE);
        p.addValue("updatedAt", JdbcSupport.toDb(n.getUpdatedAt()), Types.TIMESTAMP_WITH_TIMEZONE);
        p.addValue("completedAt", JdbcSupport.toDb(n.getCompletedAt()), Types.TIMESTAMP_WITH_TIMEZONE);
        p.addValue("lockedBy", n.getLockedBy());
        p.addValue("lockedUntil", JdbcSupport.toDb(n.getLockedUntil()), Types.TIMESTAMP_WITH_TIMEZONE);
        p.addValue("winningChannel", n.getWinningChannel() == null ? null : n.getWinningChannel().name());
        p.addValue("winningAttemptId", n.getWinningAttemptId());
        p.addValue("failureCode", n.getFailureCode());
        p.addValue("failureMessage", n.getFailureMessage());
        return p;
    }

    private Notification mapRow(ResultSet rs, int rowNum) throws SQLException {
        Channel winningChannel = rs.getString("winning_channel") == null
                ? null : Channel.valueOf(rs.getString("winning_channel"));
        return new Notification(
                rs.getString("id"),
                rs.getString("idempotency_key"),
                rs.getString("request_hash"),
                rs.getString("recipient_id"),
                rs.getString("template_key"),
                rs.getString("policy_key"),
                rs.getInt("policy_version"),
                Priority.valueOf(rs.getString("priority")),
                NotificationStatus.valueOf(rs.getString("status")),
                readPlan(rs.getString("plan_json")),
                rs.getInt("current_step_index"),
                rs.getInt("attempts_on_current_step"),
                JdbcSupport.instant(rs, "next_run_at"),
                JdbcSupport.instant(rs, "expires_at"),
                JdbcSupport.instant(rs, "created_at"),
                JdbcSupport.instant(rs, "updated_at"),
                JdbcSupport.instant(rs, "completed_at"),
                rs.getString("locked_by"),
                JdbcSupport.instant(rs, "locked_until"),
                winningChannel,
                rs.getString("winning_attempt_id"),
                rs.getString("failure_code"),
                rs.getString("failure_message")
        );
    }

    private String writePlan(List<ResolvedStep> plan) {
        try {
            return objectMapper.writeValueAsString(plan);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Unable to serialize notification plan", e);
        }
    }

    private List<ResolvedStep> readPlan(String json) {
        try {
            return objectMapper.readValue(json, PLAN_TYPE);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Unable to deserialize notification plan", e);
        }
    }
}
