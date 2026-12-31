package storeagent.identity;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

record LimitPolicy(Integer run_requests_per_minute, Integer uploads_per_hour, Long version) {
  static final LimitPolicy DEFAULT = new LimitPolicy(null, null, 0L);

  LimitPolicy {
    if (version == null
        || version < 0
        || (run_requests_per_minute != null
            && (run_requests_per_minute < 1 || run_requests_per_minute > 600))
        || (uploads_per_hour != null && (uploads_per_hour < 1 || uploads_per_hour > 1000)))
      throw PublicFailure.invalid("请求频率或版本无效");
  }

  // JSON null means "restore the default". Missing, fractional and coerced values must not reset
  // it.
  @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
  static LimitPolicy parse(JsonNode body) {
    var run = body.path("run_requests_per_minute");
    var upload = body.path("uploads_per_hour");
    var revision = body.path("version");
    if (!body.isObject()
        || body.size() != 3
        || !(run.isNull() || run.isInt())
        || !(upload.isNull() || upload.isInt())
        || !revision.isIntegralNumber()
        || !revision.canConvertToLong()) throw PublicFailure.invalid("频率设置格式无效");
    return new LimitPolicy(
        run.isNull() ? null : run.intValue(),
        upload.isNull() ? null : upload.intValue(),
        revision.longValue());
  }

  boolean usesDefaults() {
    return run_requests_per_minute == null && uploads_per_hour == null;
  }
}

@Repository
class AccountLimits {
  private final JdbcTemplate sql;

  AccountLimits(JdbcTemplate sql) {
    this.sql = sql;
  }

  LimitPolicy read(int account) {
    return sql
        .query(
            """
            SELECT run_requests_per_minute, uploads_per_hour, version
            FROM account_limit_policies WHERE account_id = ?
            """,
            (rs, i) ->
                new LimitPolicy(
                    rs.getObject(1, Integer.class), rs.getObject(2, Integer.class), rs.getLong(3)),
            account)
        .stream()
        .findFirst()
        .orElse(LimitPolicy.DEFAULT);
  }

  // Called only with the administrator and target account locks held.
  LimitPolicy replace(int account, LimitPolicy requested) {
    LimitPolicy previous = read(account);
    if (!Objects.equals(previous.version(), requested.version()))
      throw new PublicFailure(409, "CONFLICT", "其他管理员已更新请求频率，请刷新后重试");
    if (requested.equals(previous)) return previous;
    var next =
        new LimitPolicy(
            requested.run_requests_per_minute(),
            requested.uploads_per_hour(),
            previous.version() + 1);
    // Retain a version even after restoring defaults, so stale forms cannot overwrite newer edits.
    if (previous.version() == 0) {
      sql.update(
          """
          INSERT INTO account_limit_policies
          (account_id, run_requests_per_minute, uploads_per_hour, version) VALUES (?, ?, ?, ?)
          """,
          account,
          next.run_requests_per_minute(),
          next.uploads_per_hour(),
          next.version());
    } else {
      sql.update(
          """
          UPDATE account_limit_policies SET run_requests_per_minute=?, uploads_per_hour=?, version=?
          WHERE account_id=?
          """,
          next.run_requests_per_minute(),
          next.uploads_per_hour(),
          next.version(),
          account);
    }
    return next;
  }
}
