package io.github.notificationengine.repository;

import io.github.notificationengine.domain.Recipient;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.LocalTime;
import java.util.List;
import java.util.Optional;

@Repository
public class RecipientRepository {

    private final NamedParameterJdbcTemplate jdbc;
    private final RowMapper<Recipient> rowMapper = this::mapRow;

    public RecipientRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(Recipient r) {
        String sql = """
                INSERT INTO recipients (
                    id, name, email, email_opted_out, phone, sms_opted_out, push_token, push_opted_out,
                    timezone, locale, quiet_hours_start, quiet_hours_end, created_at, updated_at
                ) VALUES (
                    :id, :name, :email, :emailOptedOut, :phone, :smsOptedOut, :pushToken, :pushOptedOut,
                    :timezone, :locale, :quietHoursStart, :quietHoursEnd, :createdAt, :updatedAt
                )
                """;
        jdbc.update(sql, toParams(r));
    }

    public void update(Recipient r) {
        String sql = """
                UPDATE recipients SET
                    name = :name,
                    email = :email,
                    email_opted_out = :emailOptedOut,
                    phone = :phone,
                    sms_opted_out = :smsOptedOut,
                    push_token = :pushToken,
                    push_opted_out = :pushOptedOut,
                    timezone = :timezone,
                    locale = :locale,
                    quiet_hours_start = :quietHoursStart,
                    quiet_hours_end = :quietHoursEnd,
                    updated_at = :updatedAt
                WHERE id = :id
                """;
        jdbc.update(sql, toParams(r));
    }

    public Optional<Recipient> findById(String id) {
        return jdbc.query("SELECT * FROM recipients WHERE id = :id",
                new MapSqlParameterSource("id", id), rowMapper).stream().findFirst();
    }

    public List<Recipient> findAll() {
        return jdbc.query("SELECT * FROM recipients ORDER BY id ASC", new MapSqlParameterSource(), rowMapper);
    }

    private MapSqlParameterSource toParams(Recipient r) {
        MapSqlParameterSource p = new MapSqlParameterSource();
        p.addValue("id", r.id());
        p.addValue("name", r.name());
        p.addValue("email", r.email());
        p.addValue("emailOptedOut", r.emailOptedOut());
        p.addValue("phone", r.phone());
        p.addValue("smsOptedOut", r.smsOptedOut());
        p.addValue("pushToken", r.pushToken());
        p.addValue("pushOptedOut", r.pushOptedOut());
        p.addValue("timezone", r.timezone());
        p.addValue("locale", r.locale());
        p.addValue("quietHoursStart", r.quietHoursStart(), Types.TIME);
        p.addValue("quietHoursEnd", r.quietHoursEnd(), Types.TIME);
        p.addValue("createdAt", JdbcSupport.toDb(r.createdAt()), Types.TIMESTAMP_WITH_TIMEZONE);
        p.addValue("updatedAt", JdbcSupport.toDb(r.updatedAt()), Types.TIMESTAMP_WITH_TIMEZONE);
        return p;
    }

    private Recipient mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new Recipient(
                rs.getString("id"),
                rs.getString("name"),
                rs.getString("email"),
                rs.getBoolean("email_opted_out"),
                rs.getString("phone"),
                rs.getBoolean("sms_opted_out"),
                rs.getString("push_token"),
                rs.getBoolean("push_opted_out"),
                rs.getString("timezone"),
                rs.getString("locale"),
                rs.getObject("quiet_hours_start", LocalTime.class),
                rs.getObject("quiet_hours_end", LocalTime.class),
                JdbcSupport.instant(rs, "created_at"),
                JdbcSupport.instant(rs, "updated_at")
        );
    }
}
