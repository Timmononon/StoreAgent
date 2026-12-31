package storeagent.identity;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.*;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.*;

class UsageCacheTest {
  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
  private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
  private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
  private final UsageCache cache = new UsageCache(redis, json, meters, "fixture");

  @SuppressWarnings("unchecked")
  private final ValueOperations<String, String> values = mock(ValueOperations.class);

  private final LocalDate today = LocalDate.of(2026, 12, 31);
  private final UsageWindow window = new UsageWindow(726051, "tenant_fixture", true, today, 1, 5);
  private final String scope = cache.scope(window);
  private final String key = "fixture:usage:v1:" + scope;
  private final UsageView sample =
      new UsageView(true, today, Instant.EPOCH, List.of(new DailyUsage(today, 5, 0, 3)));

  @BeforeEach
  void setup() {
    when(redis.opsForValue()).thenReturn(values);
  }

  @AfterEach
  void close() {
    meters.close();
  }

  private double count(String outcome) {
    return meters.get("storeagent.usage.cache").tag("result", outcome).counter().count();
  }

  @Test
  void namespaceSeparatesProcessesUsersTenantsRevisionsCollectionFlagsAndMidnight() {
    assertEquals(64, scope.length());
    assertEquals(scope, cache.scope(window));
    assertNotEquals(scope, new UsageCache(redis, json, meters, "fixture").scope(window));
    for (var other :
        List.of(
            new UsageWindow(726052, "tenant_fixture", true, today, 1, 5),
            new UsageWindow(726051, "other", true, today, 1, 5),
            new UsageWindow(726051, "tenant_fixture", false, today, 1, 5),
            new UsageWindow(726051, "tenant_fixture", true, today.plusDays(1), 1, 5),
            new UsageWindow(726051, "tenant_fixture", true, today, 30, 5),
            new UsageWindow(726051, "tenant_fixture", true, today, 1, 6)))
      assertNotEquals(scope, cache.scope(other));
  }

  @Test
  void storesBoundedPositiveAndEmptyLifetimesAndValidatesTheEntireWindow() {
    var raw = new AtomicReference<String>();
    var ttl = new AtomicReference<Duration>();
    doAnswer(
            call -> {
              raw.set(call.getArgument(1));
              ttl.set(call.getArgument(2));
              return null;
            })
        .when(values)
        .set(eq(key), anyString(), any(Duration.class));
    when(values.get(key)).thenAnswer(call -> raw.get());
    assertNull(cache.read(window, scope));
    assertEquals(1, count("miss"));
    cache.write(scope, sample);
    assertTrue(ttl.get().toSeconds() >= 45 && ttl.get().toSeconds() <= 60);
    assertFalse(raw.get().contains("tenant_fixture"));
    assertEquals(sample, cache.read(window, scope));
    assertEquals(1, count("hit"));
    var encoded = raw.get();
    for (String invalid :
        List.of(
            "not json",
            "null",
            "x".repeat(16384),
            encoded.replace(scope, "other"),
            encoded.replace("\"completed\":5", "\"completed\":-1"),
            encoded.replace("\"completed\":5,", ""),
            encoded.replace("\"completed\":5", "\"completed\":null"),
            encoded.replace("\"enabled\":true", "\"enabled\":false"))) {
      raw.set(invalid);
      assertNull(cache.read(window, scope));
    }
    assertEquals(8, count("invalid"));
    var empty = new UsageView(true, null, null, List.of(new DailyUsage(today, 0, 0, 0)));
    cache.write(scope, empty);
    assertTrue(ttl.get().toSeconds() >= 5 && ttl.get().toSeconds() <= 9);
    assertEquals(empty, cache.read(window, scope));
  }

  @Test
  void cacheStorageErrorsAreCountedSeparatelyFromNormalMissesAndEmptyCharts() {
    when(values.get(key)).thenThrow(new RedisConnectionFailureException("fixture"));
    doThrow(new RedisConnectionFailureException("fixture"))
        .when(values)
        .set(eq(key), anyString(), any(Duration.class));
    assertThrows(RedisConnectionFailureException.class, () -> cache.read(window, scope));
    cache.write(scope, sample);
    assertEquals(1, count("read_error"));
    assertEquals(1, count("write_error"));
    assertEquals(0, count("miss"));
    assertEquals(0, count("hit"));
  }
}
