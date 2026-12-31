package storeagent.identity;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(
    properties = {
      "ADMIN_INVITE_CODE=test-invite",
      "PASSWORD_PBKDF2_ROUNDS=100000",
      "METRICS_READ_KEY=isolated-meter-probe-credential-12345"
    })
@AutoConfigureObservability
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(
    named = "IDENTITY_JDBC_URL",
    matches = "jdbc:mysql://127[.]0[.]0[.]1:3306/storeagent_identity_test(\\?.*)?")
class MySqlSessionTest {
  @Autowired Sessions sessions;
  @Autowired Tokens tokens;
  @Autowired JdbcTemplate sql;
  @Autowired MockMvc http;

  @org.springframework.beans.factory.annotation.Value("${DIRECTORY_PORT}")
  int directoryPort;

  @org.springframework.beans.factory.annotation.Value("${DIRECTORY_KEY}")
  String directoryKey;

  @Autowired TransactionTemplate transactions;
  @Autowired UserAdministration users;
  @Autowired AuditHistory history;
  @Autowired ObjectMapper json;
  @MockitoBean AbuseLimits limits;

  private Grant account() {
    return sessions.register("fixture_" + UUID.randomUUID(), "private test password", "user", null);
  }

  private Grant admin() {
    return sessions.register(
        "admin_" + UUID.randomUUID(), "fixture password", "admin", "test-invite");
  }

  @Test
  void accessChecksUseLiveStateAndNeverTrustTheClaimedRole() {
    var user = account();
    var p = user.principal();
    var inflated = new Principal(p.id(), p.username(), "admin", p.version());
    var renamed = new Principal(p.id(), "different", p.role(), p.version());
    assertEquals(p, sessions.authenticate(tokens.access(inflated)));
    assertThrows(PublicFailure.class, () -> sessions.authenticate(tokens.access(renamed)));
    sql.update("UPDATE accounts SET enabled=false WHERE id=?", p.id());
    assertThrows(PublicFailure.class, () -> sessions.authenticate(user.access()));
    sql.update(
        "UPDATE accounts SET enabled=true,credential_version=credential_version+1 WHERE id=?",
        p.id());
    assertThrows(PublicFailure.class, () -> sessions.authenticate(user.access()));
  }

  @Test
  void accountAndAuditTimestampsShareTheSameUtcClockAsJdbcSessions() {
    var admin = admin().principal();
    var before = Sessions.now().minusNanos(1000);
    var target = account().principal();
    users.replaceLimits(admin, target.id(), new LimitPolicy(8, null, 0L));
    var after = Sessions.now().plusNanos(1000);
    var clocks =
        sql.queryForMap(
            """
SELECT a.created_at AS account_time, s.created_at AS session_time, e.created_at AS event_time
FROM accounts a
JOIN refresh_sessions s ON a.id=s.user_id
JOIN account_admin_events e ON a.id=e.target_id
WHERE a.id=?
""",
            target.id());
    for (String name : List.of("account_time", "session_time", "event_time")) {
      var stamp = (java.time.LocalDateTime) clocks.get(name);
      assertTrue(
          !stamp.isBefore(before) && !stamp.isAfter(after), name + " was outside the UTC interval");
    }
    var stored = users.list(target.username(), 0, 1).users().getFirst().created_at();
    assertEquals(clocks.get("account_time"), stored);
  }

  @Test
  void onlyDedicatedLoopbackMetricCredentialCanReadOperationalMetrics() throws Exception {
    String path = "/internal/metrics/prometheus";
    String header = "Bearer isolated-meter-probe-credential-12345";
    var actor = admin();
    var target = account().principal();
    users.replaceLimits(actor.principal(), target.id(), new LimitPolicy(5, 10, 0L));
    assertEquals(List.of("limits_changed"), operations(target.id()));
    var internal =
        (org.springframework.test.web.servlet.request.RequestPostProcessor)
            req -> {
              req.setLocalPort(directoryPort);
              return req;
            };
    http.perform(get(path).header("Authorization", header)).andExpect(status().isNotFound());
    http.perform(get(path).with(internal).header("X-Directory-Key", directoryKey))
        .andExpect(status().isNotFound());
    http.perform(get(path).with(internal).header("Authorization", "Bearer " + actor.access()))
        .andExpect(status().isNotFound());
    http.perform(
            get("/internal/actors/" + target.id()).with(internal).header("Authorization", header))
        .andExpect(status().isNotFound());
    http.perform(
            get("/internal/actors/" + target.id())
                .with(internal)
                .header("X-Directory-Key", directoryKey))
        .andExpect(status().isOk());
    http.perform(get("/internal/metrics/env").with(internal).header("Authorization", header))
        .andExpect(status().isNotFound());
    var metrics =
        http.perform(get(path).with(internal).header("Authorization", header))
            .andExpect(status().isOk())
            .andExpect(header().string("Cache-Control", "no-store"))
            .andReturn()
            .getResponse()
            .getContentAsString();
    assertTrue(metrics.contains("storeagent_proxy_rejected_total"));
    assertTrue(metrics.contains("storeagent_usage_cache_total"));
    assertTrue(metrics.contains("storeagent_usage_aggregate_seconds_count"));
    assertTrue(metrics.contains("storeagent_usage_pending"));
    assertTrue(metrics.contains("storeagent_admin_audit_seconds_count"));
    assertTrue(metrics.contains("storeagent_admin_mutation_seconds_count"));
    for (String forbidden :
        List.of(
            target.username(),
            actor.principal().username(),
            actor.access(),
            actor.refresh(),
            directoryKey,
            "isolated-meter-probe-credential-12345")) {
      assertFalse(metrics.contains(forbidden));
    }
  }

  private List<String> operations(int target) {
    return history.list(target, null, null, null, null, null, 100).events().stream()
        .map(AuditEvent::operation)
        .toList();
  }

  @Test
  void accountChangesAndAuditRollBackTogetherAndOnlyRealChangesRevokeSessions() {
    var admin = admin().principal();
    var target = account();
    int id = target.principal().id();
    transactions.executeWithoutResult(
        tx -> {
          users.change(admin, id, new UserChange("admin", false));
          assertEquals(0, active(id));
          assertEquals(List.of("account_disabled", "role_changed"), operations(id));
          tx.setRollbackOnly();
        });
    assertTrue(operations(id).isEmpty());
    assertEquals(target.principal(), sessions.authenticate(target.access()));
    assertEquals(1, active(id));
    users.change(admin, id, new UserChange("user", true));
    assertTrue(operations(id).isEmpty());
    users.change(admin, id, new UserChange("admin", false));
    assertEquals(0, active(id));
    users.change(admin, id, new UserChange(null, true));
    assertEquals(List.of("account_enabled", "account_disabled", "role_changed"), operations(id));
    assertThrows(PublicFailure.class, () -> sessions.authenticate(target.access()));
  }

  @Test
  void auditIsAdminOnlyUsesStableCursorAndKeepsLegacyActions() throws Exception {
    var a = admin();
    var t = account();
    int actor = a.principal().id(), target = t.principal().id();
    var route = "/v1/admin/users/audit-events";
    for (String action : List.of("account_changed", "password_reset", "account_disabled")) {
      sql.update(
          "INSERT INTO account_admin_events(actor_id,target_id,operation,created_at) "
              + "VALUES(?,?,?,'2026-03-07 16:12:13.456789')",
          actor,
          target,
          action);
    }
    http.perform(get(route).header("Authorization", "Bearer " + t.access()))
        .andExpect(status().isForbidden());
    var first =
        http.perform(
                get(route)
                    .header("Authorization", "Bearer " + a.access())
                    .param("target_id", "" + target)
                    .param("actor_id", "" + actor)
                    .param("from", "2026-03-07T16:12:13Z")
                    .param("until", "2026-03-07T16:12:14Z")
                    .param("size", "2"))
            .andExpect(status().isOk())
            .andExpect(
                header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")))
            .andExpect(jsonPath("$.events.length()").value(2))
            .andExpect(jsonPath("$.events[0].operation").value("account_disabled"))
            .andExpect(jsonPath("$.events[0].actor_username").value(a.principal().username()))
            .andExpect(jsonPath("$.events[0].target_username").value(t.principal().username()))
            .andExpect(jsonPath("$.events[0].created_at").value("2026-03-07T16:12:13.456789Z"))
            .andExpect(jsonPath("$.events[1].operation").value("password_reset"))
            .andReturn()
            .getResponse()
            .getContentAsByteArray();
    var page = json.readTree(first);
    assertEquals(7, page.get("events").get(0).size());
    assertFalse(page.toString().contains("password_hash"));
    String cursor = page.get("next_cursor").asText();
    sql.update(
        "INSERT INTO account_admin_events(actor_id,target_id,operation,created_at) "
            + "VALUES(?,?,'account_enabled','2026-03-07 16:12:13.456789')",
        actor,
        target);
    http.perform(
            get(route)
                .header("Authorization", "Bearer " + a.access())
                .param("target_id", "" + target)
                .param("cursor", cursor)
                .param("size", "2"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.events.length()").value(1))
        .andExpect(jsonPath("$.events[0].operation").value("account_changed"))
        .andExpect(jsonPath("$.next_cursor").isEmpty());
    http.perform(
            get(route)
                .header("Authorization", "Bearer " + a.access())
                .param("target_id", "" + target)
                .param("operation", "password_reset"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.events.length()").value(1));
    for (String invalid :
        List.of(
            "size=0",
            "size=101",
            "operation=unknown",
            "target_id=-1",
            "cursor=oops",
            "from=2026-02-01T00:00:00Z&until=2025-01-01T00:00:00Z")) {
      http.perform(get(route + "?" + invalid).header("Authorization", "Bearer " + a.access()))
          .andExpect(status().isBadRequest());
    }
  }

  @Test
  void onlyAdminCanSetAndRestoreVersionedLimitsWithoutInvalidatingCredentials() throws Exception {
    var a = admin();
    var t = account();
    int target = t.principal().id();
    String route = "/v1/admin/users/" + target + "/limits";
    String policy =
        """
        {"run_requests_per_minute":3,"uploads_per_hour":5,"version":0}
        """;
    String auth = "Bearer " + a.access();
    http.perform(get(route).header("Authorization", "Bearer " + t.access()))
        .andExpect(status().isForbidden());
    http.perform(
            put(route)
                .header("Authorization", "Bearer " + t.access())
                .contentType("application/json")
                .content(policy))
        .andExpect(status().isForbidden());
    http.perform(get(route).header("Authorization", auth))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.version").value(0));
    for (String bad :
        List.of(
            "{}",
            policy.replace(":3", ":0"),
            policy.replace(":5", ":1001"),
            policy.replace(":3", ":2.5"),
            policy.replace(":3", ":601"),
            policy.replace(":0", ":-1"),
            policy.replace(":3", ":\"3\""),
            policy.replace(":3", ":true"),
            policy.replace("uploads_per_hour", "unrecognized"))) {
      http.perform(
              put(route).header("Authorization", auth).contentType("application/json").content(bad))
          .andExpect(status().isBadRequest());
    }
    http.perform(
            put(route)
                .header("Authorization", auth)
                .contentType("application/json")
                .content(policy))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.version").value(1));
    http.perform(
            put(route)
                .header("Authorization", auth)
                .contentType("application/json")
                .content(policy))
        .andExpect(status().isConflict());
    var saved = users.limits(target);
    assertEquals(new LimitPolicy(3, 5, 1L), saved);
    users.replaceLimits(a.principal(), target, saved);
    assertEquals(List.of("limits_changed"), operations(target));
    sessions.logout(t.refresh());
    var other = sessions.login(t.principal().username(), "private test password");
    assertEquals(saved, users.limits(target));
    assertEquals(
        new LimitPolicy(null, null, 2L),
        users.replaceLimits(a.principal(), target, new LimitPolicy(null, null, 1L)));
    assertEquals(List.of("limits_reset", "limits_changed"), operations(target));
    assertEquals(other.principal(), sessions.authenticate(other.access()));
    assertEquals(1, active(target));
  }

  @Test
  void concurrentDemotionsRevalidateTheActorUnderTheAdminLock() throws Exception {
    var left = admin().principal();
    var right = admin().principal();
    var start = new CyclicBarrier(2);
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      var l = pool.submit(() -> demote(start, left, right));
      var r = pool.submit(() -> demote(start, right, left));
      assertNotEquals(l.get(10, TimeUnit.SECONDS), r.get(10, TimeUnit.SECONDS));
    }
    assertEquals(
        1,
        sql.queryForObject(
            "SELECT COUNT(*) FROM accounts WHERE id IN (?,?) AND enabled AND role='admin'",
            Integer.class,
            left.id(),
            right.id()));
    assertEquals(1, operations(left.id()).size() + operations(right.id()).size());
  }

  private boolean demote(CyclicBarrier barrier, Principal actor, Principal target)
      throws Exception {
    barrier.await(5, TimeUnit.SECONDS);
    try {
      users.change(actor, target.id(), new UserChange("user", null));
      return true;
    } catch (PublicFailure denied) {
      assertEquals(403, denied.status);
      return false;
    }
  }

  @Test
  void concurrentResetAndRefreshInvalidateBothOldAndRacingCredentials() throws Exception {
    var actor = admin().principal();
    var target = account();
    var unaffected = account();
    int id = target.principal().id();
    var barrier = new CyclicBarrier(2);
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      var reset =
          pool.submit(
              () -> {
                barrier.await(5, TimeUnit.SECONDS);
                users.reset(actor, id, "new test password");
                return true;
              });
      var rotate =
          pool.submit(
              () -> {
                barrier.await(5, TimeUnit.SECONDS);
                return sessions.rotate(target.refresh());
              });
      assertTrue(reset.get(10, TimeUnit.SECONDS));
      rotate
          .get(10, TimeUnit.SECONDS)
          .ifPresent(
              grant -> {
                assertThrows(PublicFailure.class, () -> sessions.authenticate(grant.access()));
                assertTrue(sessions.rotate(grant.refresh()).isEmpty());
              });
    }
    assertTrue(sessions.rotate(target.refresh()).isEmpty());
    assertThrows(PublicFailure.class, () -> sessions.authenticate(target.access()));
    assertEquals(0, active(id));
    assertEquals(List.of("password_reset"), operations(id));
    assertEquals(1, active(unaffected.principal().id()));
  }

  private long active(int id) {
    return sql.queryForObject(
        "SELECT COUNT(*) FROM refresh_sessions WHERE user_id=? AND revoked_at IS NULL AND"
            + " expires_at>UTC_TIMESTAMP()",
        Long.class,
        id);
  }

  @Test
  void concurrentRotationHasOneWinnerAndRevokesOnlyItsReplacement() throws Exception {
    var initial = account();
    var other = account();
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      var start = new CountDownLatch(1);
      Callable<Boolean> rotate =
          () -> {
            start.await();
            return sessions.rotate(initial.refresh()).isPresent();
          };
      var a = pool.submit(rotate);
      var b = pool.submit(rotate);
      start.countDown();
      assertNotEquals(a.get(10, TimeUnit.SECONDS), b.get(10, TimeUnit.SECONDS));
    }
    assertEquals(0, active(initial.principal().id()));
    assertEquals(1, active(other.principal().id()));
  }

  @Test
  void concurrentLogoutAllAndRotationLeaveNoActiveCredential() throws Exception {
    var initial = account();
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      var start = new CountDownLatch(1);
      var a =
          pool.submit(
              () -> {
                start.await();
                return sessions.logoutAll(initial.principal().id());
              });
      var b =
          pool.submit(
              () -> {
                start.await();
                return sessions.rotate(initial.refresh());
              });
      start.countDown();
      a.get(10, TimeUnit.SECONDS);
      b.get(10, TimeUnit.SECONDS);
    }
    assertEquals(0, active(initial.principal().id()));
  }

  @Test
  void naturalExpiryPrecedesReplayAndCleanupObservesRetention() {
    var initial = account();
    var next = sessions.rotate(initial.refresh()).orElseThrow();
    String hash = Tokens.digest(initial.refresh());
    sql.update(
        "UPDATE refresh_sessions SET expires_at=UTC_TIMESTAMP()-INTERVAL 1 DAY WHERE token_hash=?",
        hash);
    assertTrue(sessions.rotate(initial.refresh()).isEmpty());
    assertEquals(1, active(initial.principal().id()));
    sessions.cleanup();
    assertEquals(
        1,
        sql.queryForObject(
            "SELECT COUNT(*) FROM refresh_sessions WHERE token_hash=?", Integer.class, hash));
    sql.update(
        "UPDATE refresh_sessions SET expires_at=UTC_TIMESTAMP()-INTERVAL 45 DAY WHERE token_hash=?",
        hash);
    sessions.cleanup();
    assertEquals(
        0,
        sql.queryForObject(
            "SELECT COUNT(*) FROM refresh_sessions WHERE token_hash=?", Integer.class, hash));
    assertEquals(1, sessions.logout(next.refresh()));
    assertEquals(0, sessions.logout(next.refresh()));
  }

  @Test
  void browserBoundaryChecksOriginBeforeQuotaAndNeverCachesCredentials() throws Exception {
    http.perform(
            post("/auth/login")
                .header("Origin", "https://other.invalid")
                .contentType("application/json")
                .content("{}"))
        .andExpect(status().isForbidden())
        .andExpect(
            header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")));
    verifyNoInteractions(limits);
    http.perform(get("/auth/me"))
        .andExpect(status().isUnauthorized())
        .andExpect(header().string("WWW-Authenticate", "Bearer"))
        .andExpect(
            header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")));
    http.perform(get("/internal/actors/1")).andExpect(status().isNotFound());
    http.perform(post("/auth/login").contentType("application/json").content("x".repeat(16385)))
        .andExpect(status().isPayloadTooLarge());
  }
}
