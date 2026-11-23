package storeagent.identity;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.util.UUID;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(
    named = "IDENTITY_JDBC_URL",
    matches = "jdbc:mysql://127[.]0[.]0[.]1:3306/storeagent_identity_test(\\?.*)?")
class MySqlSessionTest {
  @Autowired Sessions sessions;
  @Autowired Tokens tokens;
  @Autowired JdbcTemplate sql;
  @Autowired MockMvc http;
  @MockitoBean AbuseLimits limits;

  private Grant account() {
    return sessions.register("fixture_" + UUID.randomUUID(), "private test password", "user", null);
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
