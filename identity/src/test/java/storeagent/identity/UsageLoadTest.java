package storeagent.identity;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.http.HttpServletRequest;
import java.io.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

/** Synthetic account and loopback HTTP only. Never runs as part of an ordinary Maven build. */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "server.address=127.0.0.1",
      "PLATFORM_EVENTS_ENABLED=false",
      "DEFAULT_TENANT_ID=p0_test"
    })
@EnabledIfEnvironmentVariable(named = "STOREAGENT_USAGE_LOAD", matches = "isolated")
@EnabledIfEnvironmentVariable(
    named = "IDENTITY_JDBC_URL",
    matches = "jdbc:mysql://127[.]0[.]0[.]1:[0-9]+/storeagent_identity_test(\\?.*)?")
@EnabledIfEnvironmentVariable(
    named = "REDIS_URL",
    matches = "redis://(?:[^@/]+@)?127[.]0[.]0[.]1:[0-9]+/13")
class UsageLoadTest {
  private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
  private static final Path OUTPUT = Path.of("target", "usage-load");
  @Autowired JdbcTemplate sql;
  @Autowired Sessions sessions;
  @Autowired MeterRegistry meters;
  @Autowired ObjectMapper json;
  @LocalServerPort int port;

  @TestConfiguration(proxyBeanMethods = false)
  static class LoadBudget {
    // Preserve the real HMAC, Redis TIME and Lua work while measuring sustained throughput.
    // Only this test process changes its synthetic quota. All other paths retain their defaults.
    @Bean
    @Primary
    AbuseLimits syntheticSource(StringRedisTemplate redis) {
      return new AbuseLimits(
          redis, UUID.randomUUID().toString(), "storeagent_load_" + UUID.randomUUID()) {
        @Override
        void source(HttpServletRequest request) {
          if ("GET".equals(request.getMethod()) && "/v1/me/usage".equals(request.getRequestURI())) {
            check("me", request.getRemoteAddr(), 1_000_000, 60, 1);
          } else {
            super.source(request);
          }
        }
      };
    }
  }

  private static int option(String name, int defaultValue, int max) {
    int value =
        Integer.parseInt(
            System.getenv().getOrDefault("STOREAGENT_USAGE_" + name, "" + defaultValue));
    if (value < 1 || value > max) throw new IllegalArgumentException("Out of range: " + name);
    return value;
  }

  @Test
  void profileRealHttp() throws Exception {
    int rounds = option("ROUNDS", 3, 10);
    int perDay = option("PER_DAY", 1000, 1000);
    int days = option("DAYS", 30, 90);
    int vus = option("VUS", 12, 32);
    int owners = option("OWNERS", 1, Math.min(4, vus));
    int seconds = option("SECONDS", 15, 120);
    int warmup = option("WARMUP", 25, 120);
    if (perDay % 10 != 0) throw new IllegalArgumentException("PER_DAY must be a multiple of ten");
    Files.createDirectories(OUTPUT);
    String k6 = System.getenv().getOrDefault("K6_BIN", "k6");
    var today = LocalDate.now(ZONE);
    var accounts = new ArrayList<Grant>();
    try {
      var access = new StringJoiner(",");
      for (int i = 0; i < owners; i++) {
        var account =
            sessions.register(
                "load_" + UUID.randomUUID(), UUID.randomUUID().toString(), "user", null);
        accounts.add(account);
        access.add(account.access());
        seed(account.principal().id(), today, perDay, i + 1);
      }
      // Starting JFR for the first time may redefine classes. Exercise that path during warm-up.
      for (int r = 0; r <= rounds; r++) {
        String name = r == 0 ? "warmup" : "round-" + r;
        int duration = r == 0 ? warmup : seconds;
        var result = new LinkedHashMap<String, Object>();
        result.put("rows", 90 * perDay * owners);
        result.put("owners", owners);
        result.put("days", days);
        result.put("vus", vus);
        result.put("seconds", duration);
        result.put("warmup_seconds", warmup);
        try (var profile = new UsageLoadProfile(OUTPUT, name, meters)) {
          var http = run(k6, name, access.toString(), today, perDay, days, vus, duration, profile);
          result.put("http", http);
          result.put("jvm", profile.finish());
        }
        assertEquals(today, LocalDate.now(ZONE), "Discard a run spanning Beijing midnight");
        json.writerWithDefaultPrettyPrinter()
            .writeValue(OUTPUT.resolve(name + ".json").toFile(), result);
        System.out.println("USAGE_PROFILE " + name + " " + json.writeValueAsString(result));
      }
    } finally {
      for (var account : accounts) {
        int owner = account.principal().id();
        sql.update(
            "DELETE FROM account_run_usage WHERE account_id=? AND tenant_id='p0_test'", owner);
        sql.update("DELETE FROM refresh_sessions WHERE user_id=?", owner);
        sql.update("DELETE FROM accounts WHERE id=?", owner);
      }
    }
  }

  private void seed(int owner, LocalDate today, int perDay, int failureTenths) {
    int rows =
        sql.update(
            """
INSERT INTO account_run_usage(tenant_id,account_id,run_id,status,usage_day,recorded_at)
WITH digit AS (
  SELECT 0 n UNION ALL SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4
  UNION ALL SELECT 5 UNION ALL SELECT 6 UNION ALL SELECT 7 UNION ALL SELECT 8 UNION ALL SELECT 9
), sequence_numbers AS (
  SELECT a.n+10*b.n+100*c.n+1000*d.n+10000*e.n AS n
  FROM digit a CROSS JOIN digit b CROSS JOIN digit c CROSS JOIN digit d CROSS JOIN digit e
)
SELECT 'p0_test', ?, CONCAT('fixture_',n),
       CASE WHEN MOD(n,10)=0 THEN 'cancelled' WHEN MOD(n,10)<=? THEN 'failed' ELSE 'completed' END,
       DATE_SUB(?, INTERVAL (n DIV ?) DAY), UTC_TIMESTAMP(6)
FROM sequence_numbers WHERE n < ?
""",
            owner,
            failureTenths,
            today,
            perDay,
            perDay * 90);
    assertEquals(perDay * 90, rows);
  }

  private com.fasterxml.jackson.databind.JsonNode run(
      String k6,
      String name,
      String access,
      LocalDate today,
      int perDay,
      int days,
      int vus,
      int seconds,
      UsageLoadProfile profile)
      throws Exception {
    Path log = OUTPUT.resolve(name + ".log");
    var builder =
        new ProcessBuilder(
            k6,
            "run",
            "--quiet",
            "--no-usage-report",
            "--address=",
            "--out",
            "csv=" + OUTPUT.resolve(name + ".csv.gz"),
            "src/test/resources/usage-load.js");
    builder.redirectErrorStream(true);
    builder.redirectOutput(log.toFile());
    var env = builder.environment();
    env.keySet()
        .removeIf(
            k ->
                !Set.of(
                        "SYSTEMROOT",
                        "PATH",
                        "WINDIR",
                        "TEMP",
                        "TMP",
                        "HOME",
                        "USERPROFILE",
                        "LOCALAPPDATA",
                        "APPDATA",
                        "LANG")
                    .contains(k.toUpperCase(Locale.ROOT)));
    env.put("FIXTURE_PORT", "" + port);
    env.put("FIXTURE_ACCESS", access);
    env.put("FIXTURE_TODAY", today.toString());
    env.put("FIXTURE_PER_DAY", "" + perDay);
    env.put("FIXTURE_DAYS", "" + days);
    env.put("FIXTURE_VUS", "" + vus);
    env.put("FIXTURE_SECONDS", "" + seconds);
    Process process = builder.start();
    try {
      long started = System.nanoTime();
      while (!process.waitFor(200, TimeUnit.MILLISECONDS)) {
        profile.sample();
        if (System.nanoTime() - started > TimeUnit.SECONDS.toNanos(seconds + 30L))
          fail("k6 timed out");
      }
      String line =
          Files.readAllLines(log).stream()
              .filter(l -> l.startsWith("USAGE_K6 "))
              .findFirst()
              .orElseThrow(() -> new AssertionError("No k6 summary. Inspect " + log));
      var http = json.readTree(line.substring("USAGE_K6 ".length()));
      assertEquals(0, process.exitValue(), () -> "k6 checks failed: " + http);
      assertEquals(0, http.required("failed_rate").asDouble());
      assertEquals(1, http.required("valid_rate").asDouble());
      assertTrue(http.required("requests").asLong() > 0);
      return http;
    } finally {
      if (process.isAlive()) process.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
    }
  }
}
