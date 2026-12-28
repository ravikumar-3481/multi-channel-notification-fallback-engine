package io.github.notificationengine.repository;

import io.github.notificationengine.domain.AttemptStatus;
import io.github.notificationengine.domain.Channel;
import io.github.notificationengine.domain.NotificationAttempt;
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
public class AttemptRepository {

    private final NamedParameterJdbcTemplate jdbc;
    private final RowMapper<NotificationAttempt> rowMapper = this::mapRow;

    public AttemptRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(NotificationAttempt a) {
        String sql = """
                INSERT INTO notification_attempts (
                    id, notification_id, step_index, attempt_number, channel, destination_masked,
                    idempotency_key, provider_message_id, status, error_code, error_message,
                    accepted_at, confirmation_deadline, completed_at, created_at, updated_at
                ) VALUES (
                    :id, :notificationId, :stepIndex, :attemptNumber, :channel, :destinationMasked,
                    :idempotencyKey, :providerMessageId, :status, :errorCode, :errorMessage,
                    :acceptedAt, :confirmationDeadline, :completedAt, :createdAt, :updatedAt
                )
                """;
        jdbc.update(sql, toParams(a));
    }

    public void update(NotificationAttempt a) {
        String sql = """
                UPDATE notification_attempts SET
                    provider_message_id = :providerMessageId,
                    status = :status,
                    error_code = :errorCode,
                    error_message = :errorMessage,
                    accepted_at = :acceptedAt,
                    confirmation_deadline = :confirmationDeadline,
                    completed_at = :completedAt,
                    updated_at = :updatedAt
                WHERE id = :id
                """;
        MapSqlParameterSource p = toParams(a);
        p.addValue("id", a.getId());
        jdbc.update(sql, p);
    }

    public Optional<NotificationAttempt> findByIdForUpdate(String id) {
        return jdbc.query("SELECT * FROM notification_attempts WHERE id = :id FOR UPDATE",
                new MapSqlParameterSource("id", id), rowMapper).stream().findFirst();
    }

    public Optional<NotificationAttempt> findBySlot(String notificationId, int stepIndex, int attemptNumber) {
        String sql = "SELECT * FROM notification_attempts "
                + "WHERE notification_id = :notificationId AND step_index = :stepIndex AND attempt_number = :attemptNumber";
        MapSqlParameterSource p = new MapSqlParameterSource()
                .addValue("notificationId", notificationId)
                .addValue("stepIndex", stepIndex)
                .addValue("attemptNumber", attemptNumber);
        return jdbc.query(sql, p, rowMapper).stream().findFirst();
    }

    public List<NotificationAttempt> findOpenSending(String notificationId, int stepIndex) {
        String sql = "SELECT * FROM notification_attempts "
                + "WHERE notification_id = :notificationId AND step_index = :stepIndex AND status = 'SENDING' "
                + "ORDER BY attempt_number ASC";
        MapSqlParameterSource p = new MapSqlParameterSource()
                .addValue("notificationId", notificationId)
                .addValue("stepIndex", stepIndex);
        return jdbc.query(sql, p, rowMapper);
    }

    public Optional<NotificationAttempt> findByProviderMessageId(Channel channel, String providerMessageId) {
        String sql = "SELECT * FROM notification_attempts "
                + "WHERE channel = :channel AND provider_message_id = :providerMessageId "
                + "ORDER BY created_at ASC LIMIT 1";
        MapSqlParameterSource p = new MapSqlParameterSource()
                .addValue("channel", channel.name())
                .addValue("providerMessageId", providerMessageId);
        return jdbc.query(sql, p, rowMapper).stream().findFirst();
    }

    public List<NotificationAttempt> findByNotificationId(String notificationId) {
        String sql = "SELECT * FROM notification_attempts WHERE notification_id = :notificationId "
                + "ORDER BY created_at ASC, step_index ASC, attempt_number ASC";
        return jdbc.query(sql, new MapSqlParameterSource("notificationId", notificationId), rowMapper);
    }

    public long countDispatchAttempts(String notificationId) {
        String sql = "SELECT COUNT(*) FROM notification_attempts "
                + "WHERE notification_id = :notificationId AND status <> 'SKIPPED'";
        Long count = jdbc.queryForObject(sql, new MapSqlParameterSource("notificationId", notificationId), Long.class);
        return count == null ? 0L : count;
    }

    private MapSqlParameterSource toParams(NotificationAttempt a) {
        MapSqlParameterSource p = new MapSqlParameterSource();
        p.addValue("id", a.getId());
        p.addValue("notificationId", a.getNotificationId());
        p.addValue("stepIndex", a.getStepIndex());
        p.addValue("attemptNumber", a.getAttemptNumber());
        p.addValue("channel", a.getChannel().name());
        p.addValue("destinationMasked", a.getDestinationMasked());
        p.addValue("idempotencyKey", a.getIdempotencyKey());
        p.addValue("providerMessageId", a.getProviderMessageId());
        p.addValue("status", a.getStatus().name());
        p.addValue("errorCode", a.getErrorCode());
        p.addValue("errorMessage", a.getErrorMessage());
        p.addValue("acceptedAt", JdbcSupport.toDb(a.getAcceptedAt()), Types.TIMESTAMP_WITH_TIMEZONE);
        p.addValue("confirmationDeadline", JdbcSupport.toDb(a.getConfirmationDeadline()), Types.TIMESTAMP_WITH_TIMEZONE);
        p.addValue("completedAt", JdbcSupport.toDb(a.getCompletedAt()), Types.TIMESTAMP_WITH_TIMEZONE);
        p.addValue("createdAt", JdbcSupport.toDb(a.getCreatedAt()), Types.TIMESTAMP_WITH_TIMEZONE);
        p.addValue("updatedAt", JdbcSupport.toDb(a.getUpdatedAt()), Types.TIMESTAMP_WITH_TIMEZONE);
        return p;
    }

    private NotificationAttempt mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new NotificationAttempt(
                rs.getString("id"),
                rs.getString("notification_id"),
                rs.getInt("step_index"),
                rs.getInt("attempt_number"),
                Channel.valueOf(rs.getString("channel")),
                rs.getString("destination_masked"),
                rs.getString("idempotency_key"),
                rs.getString("provider_message_id"),
                AttemptStatus.valueOf(rs.getString("status")),
                rs.getString("error_code"),
                rs.getString("error_message"),
                JdbcSupport.instant(rs, "accepted_at"),
                JdbcSupport.instant(rs, "confirmation_deadline"),
                JdbcSupport.instant(rs, "completed_at"),
                JdbcSupport.instant(rs, "created_at"),
                JdbcSupport.instant(rs, "updated_at")
        );
    }
}
