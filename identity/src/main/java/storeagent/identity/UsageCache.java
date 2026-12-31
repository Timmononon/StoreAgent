package storeagent.identity;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.*;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

record UsageWindow(
    int owner, String tenant, boolean enabled, LocalDate today, int days, long revision) {}

/**
 * Only aggregate counts are cacheable. A fresh namespace also fences database restores on restart.
 */
@Component
class UsageCache {
  private record Entry(String scope, UsageView view) {}

  private final StringRedisTemplate redis;
  private final ObjectMapper json;
  private final ObjectReader reader;
  private final String prefix;
  private final String namespace = UUID.randomUUID().toString();
  private final Counter hit, miss, invalid, readError, writeError;

  UsageCache(
      StringRedisTemplate redis,
      ObjectMapper json,
      MeterRegistry metrics,
      @Value("${RATE_LIMIT_KEY_PREFIX:storeagent}") String prefix) {
    this.redis = redis;
    this.json = json;
    this.reader =
        json.readerFor(Entry.class)
            .with(
                DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES,
                DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES,
                DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    this.prefix = prefix + ":usage:v1:";
    hit = metrics.counter("storeagent.usage.cache", "result", "hit");
    miss = metrics.counter("storeagent.usage.cache", "result", "miss");
    invalid = metrics.counter("storeagent.usage.cache", "result", "invalid");
    readError = metrics.counter("storeagent.usage.cache", "result", "read_error");
    writeError = metrics.counter("storeagent.usage.cache", "result", "write_error");
  }

  String scope(UsageWindow w) {
    // Tenant is validated and cannot contain '|'. No account or tenant identifiers in Redis keys.
    return Tokens.digest(
        namespace
            + "|"
            + w.tenant()
            + "|"
            + w.owner()
            + "|"
            + w.enabled()
            + "|"
            + w.today()
            + "|"
            + w.days()
            + "|"
            + w.revision());
  }

  UsageView read(UsageWindow window, String scope) {
    String raw;
    try {
      raw = redis.opsForValue().get(prefix + scope);
    } catch (DataAccessException failure) {
      readError.increment();
      throw failure;
    }
    if (raw == null) {
      miss.increment();
      return null;
    }
    if (raw.length() < 16384) {
      try {
        Entry entry = reader.readValue(raw);
        if (entry != null && scope.equals(entry.scope()) && valid(window, entry.view())) {
          hit.increment();
          return entry.view();
        }
      } catch (JsonProcessingException malformed) {
        // Never log the raw value. The bounded loader replaces it after a successful SQL read.
      }
    }
    invalid.increment();
    return null;
  }

  private boolean valid(UsageWindow window, UsageView view) {
    if (view == null
        || view.enabled() != window.enabled()
        || view.days().size() != window.days()
        || (view.started_on() == null) != (view.updated_at() == null)) return false;
    var expected = window.today();
    for (DailyUsage day : view.days()) {
      if (!expected.equals(day.date())
          || day.completed() < 0
          || day.failed() < 0
          || day.cancelled() < 0) return false;
      if ((view.started_on() == null || day.date().isBefore(view.started_on()))
          && (day.completed() != 0 || day.failed() != 0 || day.cancelled() != 0)) return false;
      expected = expected.minusDays(1);
    }
    return true;
  }

  void write(String scope, UsageView view) {
    int seconds =
        view.started_on() == null
            ? ThreadLocalRandom.current().nextInt(5, 10)
            : ThreadLocalRandom.current().nextInt(45, 61);
    try {
      redis
          .opsForValue()
          .set(
              prefix + scope,
              json.writeValueAsString(new Entry(scope, view)),
              Duration.ofSeconds(seconds));
    } catch (DataAccessException | JsonProcessingException failure) {
      // SQL succeeded. This is distinct from the mandatory, fail-closed ingress rate limiter.
      writeError.increment();
    }
  }
}
