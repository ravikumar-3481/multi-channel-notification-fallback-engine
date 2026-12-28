package io.github.notificationengine.repository;

import io.github.notificationengine.domain.Channel;
import io.github.notificationengine.domain.EventType;
import io.github.notificationengine.domain.NotificationEvent;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.util.List;

@Repository
public class EventRepository {

    private final NamedParameterJdbcTemplate jdbc;
    private final RowMapper<NotificationEvent> rowMapper = this::mapRow;

    public EventRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(String notificationId, EventType eventType, Integer stepIndex, String attemptId,
                       Channel channel, String message, Instant occurredAt) {
        String sql = """
                INSERT INTO notification_events (
                    notification_id, event_type, step_index, attempt_id, channel, message, occurred_at
                ) VALUES (
                    :notificationId, :eventType, :stepIndex, :attemptId, :channel, :message, :occurredAt
                )
                """;
        MapSqlParameterSource p = new MapSqlParameterSource()
                .addValue("notificationId", notificationId)
                .addValue("eventType", eventType.name())
                .addValue("stepIndex", stepIndex, Types.INTEGER)
                .addValue("attemptId", attemptId)
                .addValue("channel", channel == null ? null : channel.name())
                .addValue("message", message)
                .addValue("occurredAt", JdbcSupport.toDb(occurredAt), Types.TIMESTAMP_WITH_TIMEZONE);
        jdbc.update(sql, p);
    }

    public List<NotificationEvent> findByNotificationId(String notificationId) {
        String sql = "SELECT * FROM notification_events WHERE notification_id = :notificationId "
                + "ORDER BY occurred_at ASC, id ASC";
        return jdbc.query(sql, new MapSqlParameterSource("notificationId", notificationId), rowMapper);
    }

    private NotificationEvent mapRow(ResultSet rs, int rowNum) throws SQLException {
        String channel = rs.getString("channel");
        return new NotificationEvent(
                rs.getLong("id"),
                rs.getString("notification_id"),
                EventType.valueOf(rs.getString("event_type")),
                JdbcSupport.nullableInt(rs, "step_index"),
                rs.getString("attempt_id"),
                channel == null ? null : Channel.valueOf(channel),
                rs.getString("message"),
                JdbcSupport.instant(rs, "occurred_at")
        );
    }
}
