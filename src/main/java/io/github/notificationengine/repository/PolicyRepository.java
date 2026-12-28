package io.github.notificationengine.repository;

import io.github.notificationengine.domain.Channel;
import io.github.notificationengine.domain.FallbackPolicy;
import io.github.notificationengine.domain.PlanStep;
import org.springframework.jdbc.core.JdbcTemplate;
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
public class PolicyRepository {

    private final NamedParameterJdbcTemplate jdbc;
    private final JdbcTemplate plainJdbc;
    private final RowMapper<FallbackPolicy> policyMapper = this::mapPolicy;

    public PolicyRepository(NamedParameterJdbcTemplate jdbc, JdbcTemplate plainJdbc) {
        this.jdbc = jdbc;
        this.plainJdbc = plainJdbc;
    }

    public Optional<FallbackPolicy> findByKey(String policyKey) {
        List<FallbackPolicy> rows = jdbc.query("SELECT * FROM policies WHERE policy_key = :key",
                new MapSqlParameterSource("key", policyKey), policyMapper);
        return rows.stream().map(this::withSteps).findFirst();
    }

    public List<FallbackPolicy> findAll() {
        return jdbc.query("SELECT * FROM policies ORDER BY policy_key ASC",
                new MapSqlParameterSource(), policyMapper).stream().map(this::withSteps).toList();
    }

    private FallbackPolicy withSteps(FallbackPolicy base) {
        String sql = "SELECT * FROM policy_steps WHERE policy_key = :key ORDER BY step_index ASC";
        List<PlanStep> steps = jdbc.query(sql, new MapSqlParameterSource("key", base.policyKey()), (srs, i) ->
                new PlanStep(
                        Channel.valueOf(srs.getString("channel")),
                        srs.getInt("max_attempts"),
                        srs.getInt("retry_delay_seconds"),
                        srs.getDouble("backoff_multiplier"),
                        srs.getInt("confirmation_timeout_seconds")
                ));
        return new FallbackPolicy(base.policyKey(), base.version(), base.name(), base.description(),
                steps, base.createdAt(), base.updatedAt());
    }

    public boolean existsByKey(String policyKey) {
        Integer count = plainJdbc.queryForObject("SELECT COUNT(*) FROM policies WHERE policy_key = ?",
                Integer.class, policyKey);
        return count != null && count > 0;
    }

    public void insert(FallbackPolicy policy) {
        String sql = """
                INSERT INTO policies (policy_key, version, name, description, created_at, updated_at)
                VALUES (:policyKey, :version, :name, :description, :createdAt, :updatedAt)
                """;
        MapSqlParameterSource p = new MapSqlParameterSource()
                .addValue("policyKey", policy.policyKey())
                .addValue("version", policy.version())
                .addValue("name", policy.name())
                .addValue("description", policy.description())
                .addValue("createdAt", JdbcSupport.toDb(policy.createdAt()), Types.TIMESTAMP_WITH_TIMEZONE)
                .addValue("updatedAt", JdbcSupport.toDb(policy.updatedAt()), Types.TIMESTAMP_WITH_TIMEZONE);
        jdbc.update(sql, p);

        String stepSql = """
                INSERT INTO policy_steps (
                    policy_key, step_index, channel, max_attempts, retry_delay_seconds,
                    backoff_multiplier, confirmation_timeout_seconds
                ) VALUES (
                    :policyKey, :stepIndex, :channel, :maxAttempts, :retryDelaySeconds,
                    :backoffMultiplier, :confirmationTimeoutSeconds
                )
                """;
        for (int i = 0; i < policy.steps().size(); i++) {
            PlanStep step = policy.steps().get(i);
            MapSqlParameterSource sp = new MapSqlParameterSource()
                    .addValue("policyKey", policy.policyKey())
                    .addValue("stepIndex", i)
                    .addValue("channel", step.channel().name())
                    .addValue("maxAttempts", step.maxAttempts())
                    .addValue("retryDelaySeconds", step.retryDelaySeconds())
                    .addValue("backoffMultiplier", step.backoffMultiplier())
                    .addValue("confirmationTimeoutSeconds", step.confirmationTimeoutSeconds());
            jdbc.update(stepSql, sp);
        }
    }

    private FallbackPolicy mapPolicy(ResultSet rs, int rowNum) throws SQLException {
        return new FallbackPolicy(
                rs.getString("policy_key"),
                rs.getInt("version"),
                rs.getString("name"),
                rs.getString("description"),
                List.of(),
                JdbcSupport.instant(rs, "created_at"),
                JdbcSupport.instant(rs, "updated_at")
        );
    }
}
