package storeagent.identity;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Constants;
import io.micrometer.core.annotation.Timed;
import java.time.*;
import java.util.List;
import java.util.Set;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.springframework.stereotype.Service;

record AuditEvent(
    String id,
    int actor_id,
    String actor_username,
    int target_id,
    String target_username,
    String operation,
    Instant created_at) {}

record AuditPage(List<AuditEvent> events, String next_cursor) {}

record AuditRow(
    long id,
    int actor,
    String actorName,
    int target,
    String targetName,
    String operation,
    LocalDateTime createdAt) {
  AuditEvent view() {
    return new AuditEvent(
        Long.toString(id),
        actor,
        actorName,
        target,
        targetName,
        operation,
        createdAt.toInstant(ZoneOffset.UTC));
  }
}

// This mapper has no account/entity write methods. All column names and ordering are fixed here.
@Mapper
interface AuditEventMapper {
  @Select(
      """
      SELECT e.id, e.actor_id, actor.username AS actor_name, e.target_id,
             target.username AS target_name, e.operation, e.created_at
      FROM account_admin_events e
      LEFT JOIN accounts actor ON actor.id = e.actor_id
      LEFT JOIN accounts target ON target.id = e.target_id
      ${ew.customSqlSegment}
      LIMIT #{limit}
      """)
  List<AuditRow> search(
      @Param(Constants.WRAPPER) QueryWrapper<AuditRow> filters, @Param("limit") int limit);
}

@Service
class AuditHistory {
  static final Set<String> OPERATIONS =
      Set.of(
          "account_changed",
          "role_changed",
          "account_enabled",
          "account_disabled",
          "password_reset",
          "limits_changed",
          "limits_reset");
  private final AuditEventMapper mapper;

  AuditHistory(AuditEventMapper mapper) {
    this.mapper = mapper;
  }

  private record Cursor(LocalDateTime time, long id) {
    static Cursor parse(String encoded) {
      try {
        if (encoded.length() > 64) throw new IllegalArgumentException();
        var parts = encoded.split("_", -1);
        if (parts.length != 2 || !parts[1].matches("[1-9][0-9]{0,18}"))
          throw new IllegalArgumentException();
        LocalDateTime at = LocalDateTime.parse(parts[0]);
        if (at.getNano() % 1000 != 0 || at.getYear() < 1000 || at.getYear() > 9999)
          throw new IllegalArgumentException();
        return new Cursor(at, Long.parseLong(parts[1]));
      } catch (DateTimeException | IllegalArgumentException bad) {
        throw PublicFailure.invalid("操作记录游标无效");
      }
    }
  }

  private static LocalDateTime utc(Instant time) {
    if (time == null) return null;
    if (time.isBefore(Instant.parse("1000-01-01T00:00:00Z"))
        || time.isAfter(Instant.parse("9999-12-31T23:59:59.999999Z")))
      throw PublicFailure.invalid("时间超出范围");
    return LocalDateTime.ofInstant(time, ZoneOffset.UTC);
  }

  @Timed(value = "storeagent.admin.audit", histogram = true)
  public AuditPage list(
      Integer target,
      Integer actor,
      String operation,
      Instant from,
      Instant until,
      String cursor,
      int size) {
    if (size < 1
        || size > 100
        || (target != null && target < 1)
        || (actor != null && actor < 1)
        || (operation != null && !OPERATIONS.contains(operation))
        || (from != null && until != null && !from.isBefore(until)))
      throw PublicFailure.invalid("操作记录筛选参数无效");

    var query =
        new QueryWrapper<AuditRow>()
            .eq(target != null, "e.target_id", target)
            .eq(actor != null, "e.actor_id", actor)
            .eq(operation != null, "e.operation", operation)
            .ge(from != null, "e.created_at", utc(from))
            .lt(until != null, "e.created_at", utc(until));
    if (cursor != null) {
      var before = Cursor.parse(cursor);
      query.and(
          q ->
              q.lt("e.created_at", before.time())
                  .or(same -> same.eq("e.created_at", before.time()).lt("e.id", before.id())));
    }
    var rows = mapper.search(query.orderByDesc("e.created_at", "e.id"), size + 1);
    String next = null;
    if (rows.size() > size) {
      AuditRow last = rows.get(size - 1);
      next = last.createdAt() + "_" + last.id();
    }
    return new AuditPage(rows.stream().limit(size).map(AuditRow::view).toList(), next);
  }
}
