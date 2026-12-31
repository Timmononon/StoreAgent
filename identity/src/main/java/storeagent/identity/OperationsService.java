package storeagent.identity;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.timelimiter.TimeLimiterConfig;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.circuitbreaker.resilience4j.Resilience4JCircuitBreakerFactory;
import org.springframework.cloud.client.circuitbreaker.CircuitBreaker;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

record ServiceView(String name, String status, Long latency_ms, String reason) {}

record HealthSnapshot(Instant checkedAt, Boolean rerankEnabled, List<ServiceView> services) {}

/** Read-only local probes. No request, token, prompt or document content is forwarded here. */
@Service
class OperationsService {
  private static final String GROUP = "platformProbes";
  private static final int MAX_BODY = 32768;
  private final Map<String, CircuitBreaker> breakers = new HashMap<>();
  private final JdbcTemplate sql;
  private final StringRedisTemplate redis;
  private final ObjectMapper json;
  private final URI engine;
  private final URI reranker;
  private final HttpClient client =
      HttpClient.newBuilder()
          .connectTimeout(Duration.ofMillis(400))
          .followRedirects(HttpClient.Redirect.NEVER)
          .proxy(HttpClient.Builder.NO_PROXY)
          .version(HttpClient.Version.HTTP_1_1)
          .build();

  OperationsService(
      JdbcTemplate sql,
      StringRedisTemplate redis,
      ObjectMapper json,
      Resilience4JCircuitBreakerFactory factory,
      @Value("${ENGINE_PORT}") int enginePort,
      @Value("${RERANKER_HEALTH_PORT:0}") int rerankerPort) {
    this.sql = sql;
    this.redis = redis;
    this.json = json;
    this.engine = loopback(enginePort, "/health/ready");
    this.reranker = rerankerPort == 0 ? null : loopback(rerankerPort, "/health");
    factory
        .getCircuitBreakerRegistry()
        .addConfiguration(
            GROUP,
            CircuitBreakerConfig.custom()
                .slidingWindowSize(4)
                .minimumNumberOfCalls(3)
                .failureRateThreshold(75)
                .waitDurationInOpenState(Duration.ofSeconds(15))
                .permittedNumberOfCallsInHalfOpenState(1)
                .build());
    factory
        .getTimeLimiterRegistry()
        .addConfiguration(
            GROUP,
            TimeLimiterConfig.custom()
                .timeoutDuration(Duration.ofMillis(1200))
                .cancelRunningFuture(true)
                .build());
    for (String service : List.of("mysql", "redis", "engine", "reranker"))
      breakers.put(service, factory.create("health-" + service, GROUP));
  }

  private static URI loopback(int port, String path) {
    if (port < 1 || port > 65535) throw new IllegalArgumentException("Invalid probe port");
    return URI.create("http://127.0.0.1:" + port + path);
  }

  @PreDestroy
  void close() {
    client.shutdownNow();
  }

  HealthSnapshot collect() {
    var mysql =
        async(
            "mysql",
            () -> {
              if (!Integer.valueOf(1).equals(sql.queryForObject("SELECT 1", Integer.class)))
                throw new ProbeFailure("数据库未就绪");
              return null;
            });
    var cache =
        async(
            "redis",
            () -> {
              String response =
                  redis.execute((RedisCallback<String>) connection -> connection.ping());
              if (!"PONG".equals(response)) throw new ProbeFailure("Redis 未就绪");
              return null;
            });
    var runtime = async("engine", () -> health(engine));
    var gpu = reranker == null ? null : async("reranker", () -> health(reranker));
    Probe result = runtime.join();
    Boolean enabled = null;
    if (result.body != null) {
      JsonNode configured = result.body.at("/provider_runtime/rerank/enabled");
      if (configured.isBoolean()) enabled = configured.booleanValue();
    }
    ServiceView rerank =
        gpu == null ? new ServiceView("reranker", "unknown", null, "未配置本机重排探测") : gpu.join().view;
    if (Boolean.FALSE.equals(enabled)) rerank = new ServiceView("reranker", "disabled", null, null);
    ServiceView engineState = result.view;
    if (result.body != null && "not_ready".equals(result.body.path("status").textValue()))
      engineState =
          new ServiceView("engine", "down", result.view.latency_ms(), notReady(result.body));
    return new HealthSnapshot(
        Instant.now(),
        enabled,
        List.of(
            new ServiceView("gateway", "up", null, null),
            mysql.join().view,
            cache.join().view,
            engineState,
            worker(result.body),
            rerank));
  }

  private static String notReady(JsonNode engine) {
    // Only report explicit health flags. Never forward provider messages or endpoint details.
    List<String> reasons = new ArrayList<>();
    if (flag(engine, "/provider_runtime/running", false)) reasons.add("模型运行时未启动");
    if (flag(engine, "/provider_runtime/embedding/ready", false)) reasons.add("嵌入服务未就绪");
    if (flag(engine, "/document_catalog/available", false)) reasons.add("文档目录不可用");
    if (flag(engine, "/indexing_worker/required", true)
        && flag(engine, "/indexing_worker/ready", false)) reasons.add("必需的索引进程未就绪");
    if (flag(engine, "/sql_assistant/enabled", true) && flag(engine, "/sql_assistant/ready", false))
      reasons.add("SQL 助手未就绪");
    if (flag(engine, "/web_research/enabled", true) && flag(engine, "/web_research/ready", false))
      reasons.add("联网检索未就绪");
    if (flag(engine, "/sandbox/enabled", true) && flag(engine, "/sandbox/ready", false))
      reasons.add("沙箱未就绪");
    return reasons.isEmpty() ? "引擎报告尚未就绪" : String.join("、", reasons);
  }

  private static boolean flag(JsonNode engine, String path, boolean expected) {
    var value = engine.at(path);
    return value.isBoolean() && value.booleanValue() == expected;
  }

  private static ServiceView worker(JsonNode engine) {
    String name = "indexing_worker";
    if (engine == null) return new ServiceView(name, "unknown", null, "未取得引擎报告");
    var worker = engine.path("indexing_worker");
    if (!worker.path("available").isBoolean()
        || !worker.path("available").booleanValue()
        || !worker.path("ready").isBoolean())
      return new ServiceView(name, "unknown", null, "无法读取索引任务心跳");
    if (worker.path("ready").booleanValue()) return new ServiceView(name, "up", null, null);
    String reason =
        worker.path("incompatible_fresh_workers").asInt() > 0 ? "索引进程的构建配置不兼容" : "没有就绪的索引进程";
    return new ServiceView(name, "down", null, reason);
  }

  private record Probe(ServiceView view, JsonNode body) {}

  private CompletableFuture<Probe> async(String name, Supplier<JsonNode> action) {
    return CompletableFuture.supplyAsync(
        () -> {
          long start = System.nanoTime();
          return breakers
              .get(name)
              .run(
                  () -> {
                    var body = action.get();
                    return new Probe(new ServiceView(name, "up", elapsed(start), null), body);
                  },
                  failure -> new Probe(failed(name, start, failure), null));
        },
        Thread::startVirtualThread);
  }

  private static long elapsed(long start) {
    return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
  }

  private static ServiceView failed(String service, long start, Throwable failure) {
    String reason = "服务连接失败";
    for (Throwable t = failure; t != null; t = t.getCause()) {
      if (t instanceof CallNotPermittedException)
        return new ServiceView(service, "unknown", null, "连续探测失败，熔断期间暂停探测");
      if (t instanceof TimeoutException || t instanceof HttpTimeoutException) {
        reason = "探测超时";
        break;
      }
      if (t instanceof ProbeFailure known) {
        reason = known.getMessage();
        break;
      }
    }
    return new ServiceView(service, "down", elapsed(start), reason);
  }

  private static final class ProbeFailure extends RuntimeException {
    ProbeFailure(String reason) {
      super(reason);
    }
  }

  private JsonNode health(URI endpoint) {
    var request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofMillis(900)).GET().build();
    try {
      var response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
      try (var stream = response.body()) {
        int code = response.statusCode();
        if (code != 200 && !(endpoint.equals(engine) && code == 503))
          throw new ProbeFailure("健康接口响应异常");
        byte[] body = stream.readNBytes(MAX_BODY + 1);
        if (body.length > MAX_BODY) throw new ProbeFailure("健康响应过大");
        JsonNode status = json.readTree(body);
        if (status == null || !status.isObject()) throw new ProbeFailure("健康响应格式异常");
        if (endpoint.equals(engine)) {
          // A valid 503 still carries independent worker and Rerank configuration state.
          String expected = code == 200 ? "ready" : "not_ready";
          if (!expected.equals(status.path("status").textValue()))
            throw new ProbeFailure("引擎健康响应格式异常");
        } else if (!status.path("ready").booleanValue()
            || !"cuda".equals(status.path("device").textValue())) {
          throw new ProbeFailure("GPU 重排服务尚未就绪");
        }
        return status;
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new ProbeFailure("探测中断");
    } catch (HttpTimeoutException timeout) {
      throw new ProbeFailure("探测超时");
    } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
      throw new ProbeFailure("健康响应格式异常");
    } catch (IOException unreachable) {
      throw new ProbeFailure("无法连接健康接口");
    }
  }
}
