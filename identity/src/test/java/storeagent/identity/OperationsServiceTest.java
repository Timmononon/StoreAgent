package storeagent.identity;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.*;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.timelimiter.TimeLimiterRegistry;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mockito.ArgumentMatchers;
import org.springframework.cloud.circuitbreaker.resilience4j.Resilience4JCircuitBreakerFactory;
import org.springframework.cloud.circuitbreaker.resilience4j.Resilience4JConfigurationProperties;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

class OperationsServiceTest {
  private static final String READY =
      """
      {"status":"ready","provider_runtime":{"running":true,"rerank":{"enabled":true}},
       "indexing_worker":{"available":true,"ready":true},"other":"test-hidden"}
      """;
  private final ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
  private final JdbcTemplate sql = mock(JdbcTemplate.class);
  private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
  private final CircuitBreakerRegistry registry = CircuitBreakerRegistry.ofDefaults();
  private final AtomicInteger engineCalls = new AtomicInteger();
  private final AtomicInteger gpuCalls = new AtomicInteger();
  private final AtomicInteger redirected = new AtomicInteger();
  private HttpServer server;
  private OperationsService probes;
  private volatile int engineStatus = 200;
  private volatile String engineBody = READY;
  private volatile int gpuStatus = 200;

  @BeforeEach
  void start() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 128);
    server.setExecutor(pool);
    server.createContext(
        "/health/ready",
        exchange -> {
          engineCalls.incrementAndGet();
          if (engineStatus == 302) exchange.getResponseHeaders().add("Location", "/forbidden");
          reply(exchange, engineStatus, engineBody);
        });
    server.createContext(
        "/health",
        exchange -> {
          gpuCalls.incrementAndGet();
          reply(exchange, gpuStatus, "{\"ready\":true,\"device\":\"cuda\"}");
        });
    server.createContext(
        "/forbidden",
        exchange -> {
          redirected.incrementAndGet();
          reply(exchange, 200, READY);
        });
    server.start();
    int port = server.getAddress().getPort();
    var factory =
        new Resilience4JCircuitBreakerFactory(
            registry,
            TimeLimiterRegistry.ofDefaults(),
            null,
            new Resilience4JConfigurationProperties());
    factory.configureGroupExecutorService(name -> pool);
    when(sql.queryForObject("SELECT 1", Integer.class)).thenReturn(1);
    when(redis.execute(ArgumentMatchers.<RedisCallback<String>>any())).thenReturn("PONG");
    probes = new OperationsService(sql, redis, new ObjectMapper(), factory, port, port);
  }

  private static void reply(HttpExchange exchange, int code, String value) throws IOException {
    try (exchange) {
      byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
      exchange.sendResponseHeaders(code, bytes.length);
      exchange.getResponseBody().write(bytes);
    }
  }

  @AfterEach
  void close() {
    probes.close();
    server.stop(0);
    pool.close();
  }

  private static ServiceView state(HealthSnapshot snapshot, String name) {
    return snapshot.services().stream()
        .filter(item -> item.name().equals(name))
        .findFirst()
        .orElseThrow();
  }

  @Test
  void repeatedGpuFailureOpensOnlyItsBreakerAndSuccessfulHalfOpenProbeRecovers() {
    gpuStatus = 503;
    for (int i = 0; i < 3; i++) {
      HealthSnapshot health = probes.collect();
      assertEquals(Boolean.TRUE, health.rerankEnabled());
      assertEquals("down", state(health, "reranker").status());
      assertEquals("up", state(health, "engine").status());
      assertEquals("up", state(health, "indexing_worker").status());
      assertFalse(health.toString().contains("test-hidden"));
    }
    var circuit = registry.circuitBreaker("health-reranker");
    assertEquals(CircuitBreaker.State.OPEN, circuit.getState());
    ServiceView open = state(probes.collect(), "reranker");
    assertEquals("unknown", open.status());
    assertTrue(open.reason().contains("熔断"));
    assertEquals(3, gpuCalls.get());
    assertEquals(4, engineCalls.get());
    gpuStatus = 200;
    circuit.transitionToHalfOpenState();
    assertEquals("up", state(probes.collect(), "reranker").status());
    assertEquals(CircuitBreaker.State.CLOSED, circuit.getState());
    assertEquals(4, gpuCalls.get());
  }

  @Test
  void validNotReadyStillReportsWorkerAndDisabledReRank() {
    engineStatus = 503;
    engineBody =
        """
        {"status":"not_ready","provider_runtime":{"rerank":{"enabled":false}},
         "indexing_worker":{"available":true,"ready":false,"incompatible_fresh_workers":1}}
        """;
    var health = probes.collect();
    assertEquals("down", state(health, "engine").status());
    assertEquals("引擎报告尚未就绪", state(health, "engine").reason());
    assertEquals("down", state(health, "indexing_worker").status());
    assertTrue(state(health, "indexing_worker").reason().contains("不兼容"));
    assertEquals("disabled", state(health, "reranker").status());
    assertEquals(Boolean.FALSE, health.rerankEnabled());
  }

  @Test
  void readinessExplainsOnlyExplicitFailuresAndNeverEchoesProviderText() {
    engineStatus = 503;
    engineBody =
        """
        {"status":"not_ready",
         "provider_runtime":{"running":true,"embedding":{"ready":false,"error":"test-private"}},
         "document_catalog":{"available":false},
         "indexing_worker":{"required":true,"ready":false,"available":true},
         "web_research":{"enabled":false,"ready":false},
         "sql_assistant":{"ready":false},
         "sandbox":{"enabled":true,"ready":"false"}}
        """;
    var snapshot = probes.collect();
    assertEquals("嵌入服务未就绪、文档目录不可用、必需的索引进程未就绪", state(snapshot, "engine").reason());
    assertFalse(snapshot.toString().contains("test-private"));
    engineBody =
        """
        {"status":"not_ready","provider_runtime":{"embedding":{"ready":false}}}
        """;
    assertEquals("嵌入服务未就绪", state(probes.collect(), "engine").reason());
  }

  @Test
  void refusesRedirectsAndNeverExposesRawFailures() {
    engineStatus = 302;
    when(sql.queryForObject("SELECT 1", Integer.class))
        .thenThrow(new DataAccessResourceFailureException("test-sensitive-dsn"));
    var health = probes.collect();
    assertEquals(0, redirected.get());
    assertEquals("down", state(health, "engine").status());
    assertNull(health.rerankEnabled());
    assertEquals("up", state(health, "reranker").status());
    assertEquals("unknown", state(health, "indexing_worker").status());
    assertEquals("down", state(health, "mysql").status());
    assertFalse(health.toString().contains("test-sensitive-dsn"));
    engineStatus = 200;
    engineBody = "x".repeat(32769);
    assertTrue(state(probes.collect(), "engine").reason().contains("过大"));
  }

  @Test
  void timeLimitIsEnforcedForASlowRedisPing() {
    var release = new CountDownLatch(1);
    when(redis.execute(ArgumentMatchers.<RedisCallback<String>>any()))
        .thenAnswer(
            call -> {
              release.await(10, TimeUnit.SECONDS);
              return "PONG";
            });
    try {
      HealthSnapshot health = assertTimeoutPreemptively(Duration.ofSeconds(5), probes::collect);
      assertEquals("探测超时", state(health, "redis").reason());
      assertEquals("up", state(health, "engine").status());
      assertEquals("up", state(health, "mysql").status());
    } finally {
      release.countDown();
    }
  }

  @Test
  void thirtyTwoConcurrentOperatorsShareOneProbeRoundWithLiveCapacity() throws Exception {
    EngineAdmission admission = new EngineAdmission(1, 1, 1);
    var controller = new OperationsController(probes, admission);
    var start = new CyclicBarrier(32);
    var requests = new ArrayList<Future<OperationsOverview>>();
    for (int i = 0; i < 32; i++) {
      requests.add(
          pool.submit(
              () -> {
                start.await(5, TimeUnit.SECONDS);
                return controller.overview();
              }));
    }
    var times = new HashSet<>();
    for (var request : requests) times.add(request.get(5, TimeUnit.SECONDS).checked_at());
    assertEquals(1, times.size());
    assertEquals(1, engineCalls.get());
    assertEquals(1, gpuCalls.get());
    verify(sql).queryForObject("SELECT 1", Integer.class);
    verify(redis).execute(ArgumentMatchers.<RedisCallback<String>>any());
    try (var ignored = admission.acquire("POST", "/documents/upload/async")) {
      assertTrue(controller.overview().capacities().contains(new CapacityView("upload", 1, 1, 0)));
    }
    assertTrue(controller.overview().capacities().contains(new CapacityView("upload", 0, 1, 0)));
  }

  /**
   * Optional method-level comparison. The two loopback HTTP handlers are real, SQL and Redis
   * mocked.
   */
  @Test
  @EnabledIfEnvironmentVariable(named = "STOREAGENT_PROBE_BENCHMARK", matches = "true")
  void compareIndependentAndSharedProbeBursts() throws Exception {
    var independent = new Samples();
    var shared = new Samples();
    probes.collect();
    for (int round = -2; round < 15; round++) {
      // Alternate order and start each cached burst cold. Discard both warm-up rounds.
      for (int variant = 0; variant < 2; variant++) {
        boolean cache = (round & 1) == variant;
        var controller = new OperationsController(probes, new EngineAdmission(20, 10, 3));
        var start = new CyclicBarrier(32);
        var requests = new ArrayList<Future<Long>>();
        int engines = engineCalls.get();
        int gpus = gpuCalls.get();
        for (int i = 0; i < 32; i++) {
          requests.add(
              pool.submit(
                  () -> {
                    start.await(10, TimeUnit.SECONDS);
                    long began = System.nanoTime();
                    var views =
                        cache ? controller.overview().services() : probes.collect().services();
                    long elapsed = System.nanoTime() - began;
                    assertTrue(
                        views.stream().allMatch(service -> "up".equals(service.status())),
                        views::toString);
                    return elapsed;
                  }));
        }
        Samples samples = cache ? shared : independent;
        for (var request : requests) {
          long elapsed = request.get(10, TimeUnit.SECONDS);
          if (round >= 0) samples.nanos.add(elapsed);
        }
        int calls = engineCalls.get() - engines;
        assertEquals(cache ? 1 : 32, calls);
        assertEquals(calls, gpuCalls.get() - gpus);
        if (round >= 0) samples.probesPerService += calls;
      }
    }
    independent.print("independent");
    shared.print("shared");
  }

  private static class Samples {
    final List<Long> nanos = new ArrayList<>();
    int probesPerService;

    void print(String implementation) {
      for (int start = 0; start < nanos.size(); start += 32) {
        System.out.printf(
            Locale.ROOT,
            "PROBE RAW %s round=%02d ns=%s%n",
            implementation,
            start / 32 + 1,
            nanos.subList(start, start + 32));
      }
      Collections.sort(nanos);
      System.out.printf(
          Locale.ROOT,
          "PROBE BENCH %s n=%d calls_per_service=%d p50_ms=%.3f p95_ms=%.3f%n",
          implementation,
          nanos.size(),
          probesPerService,
          percentile(0.5),
          percentile(0.95));
    }

    double percentile(double p) {
      return nanos.get((int) Math.ceil(p * nanos.size()) - 1) / 1_000_000.0;
    }
  }
}
