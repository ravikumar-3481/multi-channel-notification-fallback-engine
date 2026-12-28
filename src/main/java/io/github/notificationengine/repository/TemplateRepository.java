package io.github.notificationengine.repository;

import io.github.notificationengine.domain.Channel;
import io.github.notificationengine.domain.NotificationTemplate;
import io.github.notificationengine.domain.Priority;
import io.github.notificationengine.domain.TemplateVariant;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Repository
public class TemplateRepository {

    private final NamedParameterJdbcTemplate jdbc;
    private final JdbcTemplate plainJdbc;
    private final RowMapper<NotificationTemplate> templateMapper = this::mapTemplate;

    public TemplateRepository(NamedParameterJdbcTemplate jdbc, JdbcTemplate plainJdbc) {
        this.jdbc = jdbc;
        this.plainJdbc = plainJdbc;
    }

    public Optional<NotificationTemplate> findByKey(String templateKey) {
        List<NotificationTemplate> rows = jdbc.query("SELECT * FROM templates WHERE template_key = :key",
                new MapSqlParameterSource("key", templateKey), templateMapper);
        return rows.stream().map(this::withVariants).findFirst();
    }

    public List<NotificationTemplate> findAll() {
        return jdbc.query("SELECT * FROM templates ORDER BY template_key ASC",
                new MapSqlParameterSource(), templateMapper).stream().map(this::withVariants).toList();
    }

    private NotificationTemplate withVariants(NotificationTemplate base) {
        String sql = "SELECT * FROM template_variants WHERE template_key = :key";
        Map<Channel, TemplateVariant> variants = new EnumMap<>(Channel.class);
        jdbc.query(sql, new MapSqlParameterSource("key", base.templateKey()), vrs -> {
            variants.put(Channel.valueOf(vrs.getString("channel")), new TemplateVariant(
                    vrs.getString("subject"),
                    vrs.getString("title"),
                    vrs.getString("body")
            ));
        });
        return new NotificationTemplate(base.templateKey(), base.name(), base.description(),
                base.defaultPolicyKey(), base.defaultPriority(), base.expirySeconds(), variants,
                base.createdAt(), base.updatedAt());
    }

    public boolean existsByKey(String templateKey) {
        Integer count = plainJdbc.queryForObject("SELECT COUNT(*) FROM templates WHERE template_key = ?",
                Integer.class, templateKey);
        return count != null && count > 0;
    }

    public void insert(NotificationTemplate template) {
        String sql = """
                INSERT INTO templates (
                    template_key, name, description, default_policy_key, default_priority,
                    expiry_seconds, created_at, updated_at
                ) VALUES (
                    :templateKey, :name, :description, :defaultPolicyKey, :defaultPriority,
                    :expirySeconds, :createdAt, :updatedAt
                )
                """;
        MapSqlParameterSource p = new MapSqlParameterSource()
                .addValue("templateKey", template.templateKey())
                .addValue("name", template.name())
                .addValue("description", template.description())
                .addValue("defaultPolicyKey", template.defaultPolicyKey())
                .addValue("defaultPriority", template.defaultPriority().name())
                .addValue("expirySeconds", template.expirySeconds(), Types.INTEGER)
                .addValue("createdAt", JdbcSupport.toDb(template.createdAt()), Types.TIMESTAMP_WITH_TIMEZONE)
                .addValue("updatedAt", JdbcSupport.toDb(template.updatedAt()), Types.TIMESTAMP_WITH_TIMEZONE);
        jdbc.update(sql, p);

        String variantSql = """
                INSERT INTO template_variants (template_key, channel, subject, title, body)
                VALUES (:templateKey, :channel, :subject, :title, :body)
                """;
        for (Map.Entry<Channel, TemplateVariant> entry : template.variants().entrySet()) {
            TemplateVariant v = entry.getValue();
            MapSqlParameterSource vp = new MapSqlParameterSource()
                    .addValue("templateKey", template.templateKey())
                    .addValue("channel", entry.getKey().name())
                    .addValue("subject", v.subject())
                    .addValue("title", v.title())
                    .addValue("body", v.body());
            jdbc.update(variantSql, vp);
        }
    }

    private NotificationTemplate mapTemplate(ResultSet rs, int rowNum) throws SQLException {
        return new NotificationTemplate(
                rs.getString("template_key"),
                rs.getString("name"),
                rs.getString("description"),
                rs.getString("default_policy_key"),
                Priority.valueOf(rs.getString("default_priority")),
                JdbcSupport.nullableInt(rs, "expiry_seconds"),
                Map.of(),
                JdbcSupport.instant(rs, "created_at"),
                JdbcSupport.instant(rs, "updated_at")
        );
    }
}
