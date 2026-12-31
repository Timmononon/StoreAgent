package storeagent.identity;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import io.micrometer.core.instrument.MeterRegistry;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(
    properties = {
      "PLATFORM_EVENTS_ENABLED=false",
      "DEFAULT_TENANT_ID=fixture",
      "USAGE_CACHE_ENABLED=true"
    })
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "STOREAGENT_REDIS_TEST", matches = "isolated")
@EnabledIfEnvironmentVariable(
    named = "IDENTITY_JDBC_URL",
    matches = "jdbc:mysql://127[.]0[.]0[.]1:[0-9]+/storeagent_identity_test(\\?.*)?")
@EnabledIfEnvironmentVariable(
    named = "REDIS_URL",
    matches = "redis://(?:[^@/]+@)?127[.]0[.]0[.]1:[0-9]+/13")
class MySqlUsageCacheTest {
  private static final String PREFIX = "test_" + UUID.randomUUID();
  private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
  @Autowired JdbcTemplate sql;
  @Autowired Sessions sessions;
  @Autowired PlatformProjection projection;
  @Autowired UsageService service;
  @Autowired UsageCache cache;
  @Autowired StringRedisTemplate redis;
  @Autowired MockMvc http;
  @Autowired MeterRegistry meters;
  @Autowired TransactionTemplate transactions;
  private final List<Integer> owners = new ArrayList<>();

  @DynamicPropertySource
  static void isolatedNamespace(DynamicPropertyRegistry registry) {
    registry.add("RATE_LIMIT_KEY_PREFIX", () -> PREFIX);
  }

  private Grant user() {
    var grant =
        sessions.register("usage_" + UUID.randomUUID(), UUID.randomUUID().toString(), "user", null);
    owners.add(grant.principal().id());
    return grant;
  }

  @AfterEach
  void cleanup() {
    for (int id : owners) {
      sql.update("DELETE FROM account_run_usage WHERE account_id=?", id);
      sql.update("DELETE FROM refresh_sessions WHERE user_id=?", id);
      sql.update("DELETE FROM accounts WHERE id=?", id);
    }
    // Only this test class uses this random prefix, every key has a TTL as well.
    try (var keys =
        redis.scan(
            org.springframework.data.redis.core.ScanOptions.scanOptions()
                .match(PREFIX + ":*")
                .count(100)
                .build())) {
      keys.forEachRemaining(redis::delete);
    }
  }

  private PlatformEvent run(int user, String run) {
    return new PlatformEvent(
        "evt_" + UUID.randomUUID().toString().replace("-", ""),
        "run.finalized",
        "fixture",
        user,
        Instant.now(),
        null,
        null,
        run,
        "completed");
  }

  private String key(int owner) {
    var window =
        new UsageWindow(
            owner, "fixture", false, LocalDate.now(ZONE), 7, projection.usageRevision(owner));
    return PREFIX + ":usage:v1:" + cache.scope(window);
  }

  private double count(String name) {
    return meters.get("storeagent.usage.cache").tag("result", name).counter().count();
  }

  @Test
  void legacyRowsWithNoRevisionRemainReadableAndCommittedRunsInvalidateAllWindowSizes() {
    int id = user().principal().id();
    sql.update(
        """
        INSERT INTO account_run_usage (account_id,tenant_id,run_id,status,usage_day,recorded_at)
        VALUES (?, 'fixture','old','failed',?,UTC_TIMESTAMP(6))
        """,
        id,
        LocalDate.now(ZONE));
    assertEquals(0, projection.usageRevision(id));
    var first = service.usage(id, 1);
    assertEquals(1, first.days().getFirst().failed());
    assertEquals(0, first.days().getFirst().completed());
    long ttl = redis.getExpire(key(id), TimeUnit.MILLISECONDS);
    assertTrue(ttl > 0 && ttl <= 60_000);
    assertEquals(1, service.usage(id, 30).days().getFirst().failed());
    double hits = count("hit");
    assertEquals(first, service.usage(id, 7).first(1));
    assertEquals(hits + 1, count("hit"));
    var event = run(id, "new");
    projection.project(event);
    assertEquals(1, projection.usageRevision(id));
    for (int days : List.of(1, 7, 8, 30, 31, 90)) {
      var result = service.usage(id, days);
      assertEquals(days, result.days().size());
      assertEquals(new DailyUsage(LocalDate.now(ZONE), 1, 1, 0), result.days().getFirst());
    }
    projection.project(event);
    assertEquals(1, service.usage(id, 7).days().getFirst().completed());
    assertEquals(2, projection.usageRevision(id));
  }

  @Test
  void rollbackAndAnUncommittedWriterCannotPublishAnyResultOrInvalidateTheReaders() {
    int id = user().principal().id();
    var empty = service.usage(id, 7);
    String oldKey = key(id);
    Long ttl = redis.getExpire(oldKey, TimeUnit.MILLISECONDS);
    assertTrue(ttl != null && ttl > 0 && ttl <= 9000);
    transactions.executeWithoutResult(
        tx -> {
          projection.project(run(id, "rollback"));
          assertEquals(1, service.usage(id, 7).days().getFirst().completed());
          assertFalse(redis.hasKey(key(id)));
          assertEquals(
              empty,
              CompletableFuture.supplyAsync(() -> service.usage(id, 7))
                  .orTimeout(4, TimeUnit.SECONDS)
                  .join());
          tx.setRollbackOnly();
        });
    assertEquals(0, projection.usageRevision(id));
    assertEquals(empty, service.usage(id, 7));
    projection.project(run(id, "committed"));
    assertEquals(1, service.usage(id, 7).days().getFirst().completed());
  }

  @Test
  void corruptedAndSwappedCacheEntriesRebuildAndRevokedUsersCannotReadHotResults()
      throws Exception {
    var a = user();
    var b = user();
    int owned = a.principal().id();
    int other = b.principal().id();
    projection.project(run(owned, "completed"));
    assertEquals(1, service.usage(owned, 7).days().getFirst().completed());
    String raw = redis.opsForValue().get(key(owned));
    assertNotNull(raw);
    assertFalse(raw.contains(a.principal().username()));
    assertFalse(raw.contains(a.access()));
    double invalid = count("invalid");
    redis.opsForValue().set(key(other), raw, Duration.ofSeconds(10));
    http.perform(
            get("/v1/me/usage")
                .param("account_id", "" + owned)
                .header("Authorization", "Bearer " + b.access()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.days[0].completed").value(0));
    redis.opsForValue().set(key(owned), "not-json", Duration.ofSeconds(10));
    assertEquals(1, service.usage(owned, 7).days().getFirst().completed());
    assertEquals(invalid + 2, count("invalid"));
    assertNotEquals("not-json", redis.opsForValue().get(key(owned)));
    sql.update("UPDATE accounts SET enabled=false WHERE id=?", owned);
    http.perform(get("/v1/me/usage").header("Authorization", "Bearer " + a.access()))
        .andExpect(status().isUnauthorized());
    http.perform(get("/v1/me/usage")).andExpect(status().isUnauthorized());
  }

  @Test
  void normalPersonalIngressRejectsThe121stRequestInTheSameRedisMinute() {
    var guard = new AbuseLimits(redis, UUID.randomUUID().toString(), PREFIX);
    var req = new MockHttpServletRequest("GET", "/v1/me/usage");
    // A calendar minute may roll over once. Redis tells us how many the actual bucket accepted.
    for (int i = 1; i <= 241; i++) {
      try {
        guard.source(req);
      } catch (Throttled throttled) {
        assertTrue(i >= 121 && i <= 241);
        assertEquals(429, throttled.status);
        assertTrue(throttled.retry > 0 && throttled.retry <= 60);
        try (var keys =
            redis.scan(
                org.springframework.data.redis.core.ScanOptions.scanOptions()
                    .match(PREFIX + ":accounts:me:*")
                    .build())) {
          assertTrue(keys.hasNext());
          assertEquals("121", redis.opsForHash().get(keys.next(), "used"));
        }
        return;
      }
    }
    fail("Production ingress did not enforce its 120/minute budget");
  }
}
