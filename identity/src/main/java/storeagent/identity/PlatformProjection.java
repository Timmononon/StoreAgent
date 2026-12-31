package storeagent.identity;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

record NotificationView(
    String id,
    String type,
    String document_id,
    String version_id,
    Instant occurred_at,
    Instant read_at) {}

record NotificationPage(
    boolean enabled, long unread, List<NotificationView> items, String next_cursor) {}

record NotificationRead(String id, Instant read_at) {}

record DailyUsage(LocalDate date, long completed, long failed, long cancelled) {}

record UsageView(boolean enabled, LocalDate started_on, Instant updated_at, List<DailyUsage> days) {
  UsageView {
    days = List.copyOf(days);
  }

  UsageView first(int count) {
    return days.size() == count
        ? this
        : new UsageView(enabled, started_on, updated_at, days.subList(0, count));
  }
}

@Service
class PlatformProjection {
  private static final ZoneId BEIJING = ZoneId.of("Asia/Shanghai");
  private final JdbcTemplate sql;
  private final String tenant;
  private final boolean enabled;

  PlatformProjection(
      JdbcTemplate sql,
      @Value("${DEFAULT_TENANT_ID:default}") String tenant,
      @Value("${PLATFORM_EVENTS_ENABLED:false}") boolean enabled) {
    if (!PlatformEvent.TENANT.matcher(tenant).matches())
      throw new IllegalStateException("Invalid DEFAULT_TENANT_ID");
    this.sql = sql;
    this.tenant = tenant;
    this.enabled = enabled;
  }

  String tenant() {
    return tenant;
  }

  boolean enabled() {
    return enabled;
  }

  long usageRevision(int owner) {
    return sql.queryForObject(
        """
        SELECT COALESCE((SELECT revision FROM account_usage_revisions
                         WHERE account_id=? AND tenant_id=?), 0)
        """,
        Long.class,
        owner,
        tenant);
  }

  /** Commit before returning to the synchronous consumer. Redelivery must not undo a read. */
  @Transactional
  public void project(PlatformEvent event) {
    if (!tenant.equals(event.tenantId())) throw new InvalidPlatformEvent();
    if ("run.finalized".equals(event.type())) {
      sql.update(
          """
          INSERT INTO account_run_usage
            (tenant_id, account_id, run_id, status, usage_day, recorded_at)
          VALUES (?, ?, ?, ?, ?, UTC_TIMESTAMP(6))
          ON DUPLICATE KEY UPDATE run_id=run_id
          """,
          tenant,
          event.accountId(),
          event.runId(),
          event.status(),
          event.occurredAt().atZone(BEIJING).toLocalDate());
      // A redelivery can invalidate the cache, but can never add a second Run to the chart.
      sql.update(
          """
          INSERT INTO account_usage_revisions (account_id, tenant_id, revision) VALUES (?, ?, 1)
          ON DUPLICATE KEY UPDATE revision=revision+1
          """,
          event.accountId(),
          tenant);
    } else {
      sql.update(
          """
          INSERT INTO account_notifications
            (tenant_id, account_id, event_id, event_type, document_id, version_id, occurred_at)
          VALUES (?, ?, ?, ?, ?, ?, ?)
          ON DUPLICATE KEY UPDATE event_id=event_id
          """,
          tenant,
          event.accountId(),
          event.eventId(),
          event.type(),
          event.documentId(),
          event.versionId(),
          LocalDateTime.ofInstant(event.occurredAt(), ZoneOffset.UTC));
    }
  }

  @Transactional(readOnly = true)
  public NotificationPage notifications(int owner, int size, String cursor) {
    if (size < 1 || size > 100) throw PublicFailure.invalid("通知分页大小无效");
    long before = Long.MAX_VALUE;
    if (cursor != null) {
      checkId(cursor);
      var matching =
          sql.queryForList(
              "SELECT delivery_id FROM account_notifications WHERE account_id=? AND tenant_id=? AND"
                  + " event_id=?",
              Long.class,
              owner,
              tenant,
              cursor);
      if (matching.isEmpty()) throw PublicFailure.invalid("通知分页位置无效");
      before = matching.getFirst();
    }
    var rows =
        sql.query(
            """
            SELECT event_id, event_type, document_id, version_id, occurred_at, read_at
            FROM account_notifications
            WHERE account_id=? AND tenant_id=? AND delivery_id<?
            ORDER BY delivery_id DESC LIMIT ?
            """,
            (rs, i) ->
                new NotificationView(
                    rs.getString(1),
                    rs.getString(2),
                    rs.getString(3),
                    rs.getString(4),
                    instant(rs, 5),
                    instant(rs, 6)),
            owner,
            tenant,
            before,
            size + 1);
    long unread =
        sql.queryForObject(
            "SELECT COUNT(*) FROM account_notifications WHERE account_id=? AND tenant_id=? AND"
                + " read_at IS NULL",
            Long.class,
            owner,
            tenant);
    boolean more = rows.size() > size;
    if (more) rows.removeLast();
    return new NotificationPage(enabled, unread, rows, more ? rows.getLast().id() : null);
  }

  @Transactional
  public NotificationRead markRead(int owner, String id) {
    checkId(id);
    sql.update(
        """
        UPDATE account_notifications SET read_at=COALESCE(read_at, UTC_TIMESTAMP(6))
        WHERE account_id=? AND tenant_id=? AND event_id=?
        """,
        owner,
        tenant,
        id);
    var rows =
        sql.query(
            "SELECT read_at FROM account_notifications WHERE account_id=? AND tenant_id=? AND"
                + " event_id=?",
            (rs, i) -> new NotificationRead(id, instant(rs, 1)),
            owner,
            tenant,
            id);
    if (rows.isEmpty()) throw new PublicFailure(404, "NOT_FOUND", "通知不存在");
    return rows.getFirst();
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ, timeout = 3)
  public UsageView loadUsage(int owner, int days, LocalDate today) {
    LocalDate from = today.minusDays(days - 1L);
    var counts =
        sql.query(
            """
            SELECT usage_day, SUM(status='completed'), SUM(status='failed'), SUM(status='cancelled')
            FROM account_run_usage
            WHERE account_id=? AND tenant_id=? AND usage_day BETWEEN ? AND ?
            GROUP BY usage_day ORDER BY usage_day DESC
            """,
            (rs, i) ->
                new DailyUsage(
                    rs.getObject(1, LocalDate.class), rs.getLong(2), rs.getLong(3), rs.getLong(4)),
            owner,
            tenant,
            from,
            today);
    var chart = new ArrayList<DailyUsage>(days);
    int next = 0;
    for (LocalDate date = today; !date.isBefore(from); date = date.minusDays(1)) {
      if (next < counts.size() && date.equals(counts.get(next).date()))
        chart.add(counts.get(next++));
      else chart.add(new DailyUsage(date, 0, 0, 0));
    }
    return sql.queryForObject(
        """
        SELECT MIN(usage_day), MAX(recorded_at)
        FROM account_run_usage WHERE account_id=? AND tenant_id=?
        """,
        (rs, i) -> new UsageView(enabled, rs.getObject(1, LocalDate.class), instant(rs, 2), chart),
        owner,
        tenant);
  }

  private static Instant instant(ResultSet rs, int index) throws SQLException {
    var time = rs.getObject(index, LocalDateTime.class);
    return time == null ? null : time.toInstant(ZoneOffset.UTC);
  }

  private static void checkId(String id) {
    if (!PlatformEvent.EVENT_ID.matcher(id).matches()) throw PublicFailure.invalid("通知标识无效");
  }
}
