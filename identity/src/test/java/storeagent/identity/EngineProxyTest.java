package storeagent.identity;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.nimbusds.jose.crypto.MACVerifier;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.*;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import java.io.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.mock.web.*;

class EngineProxyTest {
  private static final String UPLOAD = "/documents/upload/async";
  private static final String CREATE = "/v1/threads/t1/runs/stream";
  private static final String RECONNECT = "/v1/runs/r1/stream";
  private final Principal actor = new Principal(21, "fixture", "user", 3);
  private final Tokens tokens = new Tokens("w".repeat(40), "e".repeat(40), 10);
  private final EngineAdmission capacity = new EngineAdmission(1, 1, 1);
  private final AccountLimits limits = mock(AccountLimits.class);
  private final ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
  private HttpServer upstream;
  private EngineProxy current;

  @BeforeEach
  void start() throws IOException {
    upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 32);
    upstream.setExecutor(pool);
    upstream.start();
    when(limits.read(actor.id())).thenReturn(new LimitPolicy(3, 5, 1L));
  }

  @AfterEach
  void stop() {
    upstream.stop(0);
    if (current != null) current.shutdown();
    pool.shutdownNow();
    pool.close();
    assertTrue(capacity.snapshot().stream().allMatch(c -> c.active() == 0));
  }

  private EngineProxy proxy(Duration timeout) {
    current =
        new EngineProxy(
            tokens, null, null, upstream.getAddress().getPort(), capacity, limits, timeout);
    return current;
  }

  private MockHttpServletRequest request(String method, String path) {
    var req = new MockHttpServletRequest(method, path);
    req.addHeader("Authorization", "Bearer forged");
    req.addHeader("X-Account-Limit", "9999");
    return req;
  }

  private MockHttpServletResponse send(EngineProxy proxy, String method, String path)
      throws IOException {
    var response = new MockHttpServletResponse();
    proxy.forward(request(method, path), response, actor);
    return response;
  }

  private static void respond(HttpExchange exchange, int status) throws IOException {
    try (exchange) {
      exchange.sendResponseHeaders(status, 0);
      exchange.getResponseBody().write("response".getBytes(StandardCharsets.UTF_8));
    }
  }

  @Test
  void uploadSaturationDoesNotBlockOtherTrafficOrReachEngineTwice() throws Exception {
    CountDownLatch forwarded = new CountDownLatch(1), release = new CountDownLatch(1);
    var calls = new AtomicInteger();
    upstream.createContext(
        "/",
        exchange -> {
          if (UPLOAD.equals(exchange.getRequestURI().getPath())) {
            calls.incrementAndGet();
            forwarded.countDown();
            try {
              if (!release.await(10, TimeUnit.SECONDS)) throw new IOException("test barrier");
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
              throw new IOException(e);
            }
          }
          respond(exchange, 200);
        });
    var proxy = proxy(Duration.ofSeconds(10));
    var first = pool.submit(() -> send(proxy, "POST", UPLOAD));
    try {
      assertTrue(forwarded.await(5, TimeUnit.SECONDS));
      var error =
          assertThrows(
              CapacityExceeded.class, () -> send(proxy, "POST", "/documents/%75pload/async/"));
      assertEquals(503, error.status);
      assertEquals("2", new PublicErrors().handle(error).getHeaders().getFirst("Retry-After"));
      assertEquals(1, calls.get());
      assertEquals(200, send(proxy, "POST", CREATE).getStatus());
      assertEquals(200, send(proxy, "GET", RECONNECT).getStatus());
      assertEquals(200, send(proxy, "POST", "/v1/runs/r1/cancel").getStatus());
      assertEquals(new CapacityView("upload", 1, 1, 1), capacity.snapshot().get(2));
      verify(limits, times(2)).read(actor.id());
    } finally {
      release.countDown();
    }
    assertEquals(200, first.get(5, TimeUnit.SECONDS).getStatus());
    assertEquals(200, send(proxy, "POST", UPLOAD).getStatus());
  }

  @Test
  void signedDelegationOnlyAndRateLimitHeadersSurvive429() throws Exception {
    var delegated = new AtomicReference<String>();
    var forged = new AtomicReference<String>();
    upstream.createContext(
        "/",
        exchange -> {
          delegated.set(exchange.getRequestHeaders().getFirst("Authorization"));
          forged.set(exchange.getRequestHeaders().getFirst("X-Account-Limit"));
          var headers = exchange.getResponseHeaders();
          headers.add("RateLimit-Limit", "3");
          headers.add("RateLimit-Remaining", "0");
          headers.add("RateLimit-Reset", "1800000042");
          headers.add("Retry-After", "15");
          respond(exchange, 429);
        });
    var response = send(proxy(Duration.ofSeconds(5)), "POST", CREATE);
    assertEquals(429, response.getStatus());
    assertEquals("3", response.getHeader("RateLimit-Limit"));
    assertEquals("0", response.getHeader("RateLimit-Remaining"));
    assertEquals("1800000042", response.getHeader("RateLimit-Reset"));
    assertEquals("15", response.getHeader("Retry-After"));
    assertNull(forged.get());
    var jwt = SignedJWT.parse(delegated.get().substring(7));
    assertTrue(jwt.verify(new MACVerifier("e".repeat(40))));
    var claims = jwt.getJWTClaimsSet();
    assertEquals(List.of("storeagent-engine"), claims.getAudience());
    assertEquals(3, claims.getIntegerClaim("run_requests_per_minute"));
    assertEquals(5, claims.getIntegerClaim("uploads_per_hour"));
    assertEquals(actor.id(), claims.getIntegerClaim("uid"));
    assertNull(
        SignedJWT.parse(tokens.access(actor)).getJWTClaimsSet().getClaim("uploads_per_hour"));
  }

  @Test
  void disconnectReleasesStreamAndResumeForwardsCursorWithoutANewRun() throws Exception {
    List<String> received = new CopyOnWriteArrayList<>();
    var cursor = new AtomicReference<String>();
    upstream.createContext(
        "/",
        exchange -> {
          received.add(exchange.getRequestURI().getPath());
          cursor.set(exchange.getRequestHeaders().getFirst("Last-Event-ID"));
          exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
          exchange.getResponseHeaders().add("X-Run-ID", "r1");
          exchange.getResponseHeaders().add("X-Thread-Version", "4");
          respond(exchange, 200);
        });
    var proxy = proxy(Duration.ofSeconds(5));
    var gone =
        new MockHttpServletResponse() {
          @Override
          public ServletOutputStream getOutputStream() {
            return new ServletOutputStream() {
              public void write(int b) throws IOException {
                throw new IOException("client disconnected");
              }

              public void setWriteListener(WriteListener listener) {}

              public boolean isReady() {
                return true;
              }
            };
          }
        };
    assertThrows(IOException.class, () -> proxy.forward(request("POST", CREATE), gone, actor));
    assertEquals("r1", gone.getHeader("X-Run-ID"));
    assertEquals(0, capacity.snapshot().getFirst().active());
    var resume = request("GET", RECONNECT);
    resume.addHeader("Last-Event-ID", "7");
    proxy.forward(resume, new MockHttpServletResponse(), actor);
    assertEquals(List.of(CREATE, RECONNECT), received);
    assertEquals("7", cursor.get());
    verify(limits, times(1)).read(actor.id());
  }

  @Test
  void timeoutAndFailedPolicyLookupReturnThePermit() throws Exception {
    var calls = new AtomicInteger();
    CountDownLatch release = new CountDownLatch(1);
    upstream.createContext(
        "/",
        exchange -> {
          calls.incrementAndGet();
          try (exchange) {
            release.await(5, TimeUnit.SECONDS);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
        });
    var fast = proxy(Duration.ofMillis(400));
    try {
      var error = assertThrows(PublicFailure.class, () -> send(fast, "POST", CREATE));
      assertEquals(504, error.status);
      assertEquals(1, calls.get());
      assertEquals(0, capacity.snapshot().getFirst().active());
    } finally {
      release.countDown();
    }
    when(limits.read(actor.id())).thenThrow(PublicFailure.unavailable());
    var storage = assertThrows(PublicFailure.class, () -> send(fast, "POST", CREATE));
    assertEquals("STORAGE_UNAVAILABLE", storage.code);
    assertEquals(1, calls.get());
  }

  @Test
  void halfOpenStreamAfterHeadersCannotHoardTheLastPermit() throws Exception {
    var firstByte = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    upstream.createContext(
        "/",
        exchange -> {
          try (exchange) {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            exchange.getResponseBody().write(": first\n\n".getBytes(StandardCharsets.UTF_8));
            exchange.getResponseBody().flush();
            firstByte.countDown();
            release.await(10, TimeUnit.SECONDS);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
        });
    var proxy = proxy(Duration.ofMillis(500));
    var first = pool.submit(() -> send(proxy, "GET", RECONNECT));
    try {
      assertTrue(firstByte.await(3, TimeUnit.SECONDS));
      assertThrows(CapacityExceeded.class, () -> send(proxy, "GET", RECONNECT));
      assertEquals(200, first.get(3, TimeUnit.SECONDS).getStatus());
      assertEquals(0, capacity.snapshot().get(1).active());
    } finally {
      release.countDown();
    }
  }

  @Test
  void capacityIsIndependentForEveryRouteAndCannotBeIncreasedByClosingTwice() {
    assertThrows(IllegalArgumentException.class, () -> new EngineAdmission(0, 1, 1));
    try (var stream = capacity.acquire("POST", CREATE);
        var reconnect = capacity.acquire("GET", RECONNECT);
        var upload = capacity.acquire("POST", UPLOAD)) {
      assertThrows(CapacityExceeded.class, () -> capacity.acquire("POST", "/v1/threads/t2/runs"));
      assertThrows(CapacityExceeded.class, () -> capacity.acquire("GET", RECONNECT));
      assertThrows(CapacityExceeded.class, () -> capacity.acquire("POST", UPLOAD));
      assertFalse(capacity.acquire("POST", "/v1/runs/r1/resume").metered());
      assertFalse(capacity.acquire("POST", "/v1/runs/r1/cancel").metered());
      assertFalse(capacity.acquire("POST", "/auth/login").metered());
      reconnect.close();
      reconnect.close();
      assertEquals(0, capacity.snapshot().get(1).active());
    }
  }

  @Test
  @EnabledIfEnvironmentVariable(named = "STOREAGENT_PROXY_BENCHMARK", matches = "true")
  void compareAdmissionDuringSlowUploads() throws Exception {
    // A synthetic upstream has exactly eight shared slots and rejects work when full.
    // Neither this model nor the timings describe a production FastAPI or model server.
    for (int maxUploads : List.of(100, 3)) {
      var admission = new EngineAdmission(20, 10, maxUploads);
      var proxy =
          new EngineProxy(
              tokens,
              null,
              null,
              upstream.getAddress().getPort(),
              admission,
              limits,
              Duration.ofSeconds(90));
      var slots = new Semaphore(8);
      var ready = new CountDownLatch(8);
      var release = new CountDownLatch(1);
      var uploads = new AtomicInteger();
      var occupied = new ArrayList<Future<Integer>>();
      var context =
          upstream.createContext(
              "/",
              exchange -> {
                boolean upload = UPLOAD.equals(exchange.getRequestURI().getPath());
                if (upload) uploads.incrementAndGet();
                try (exchange) {
                  if (!slots.tryAcquire()) {
                    exchange.sendResponseHeaders(503, -1);
                    return;
                  }
                  try {
                    if (upload) {
                      ready.countDown();
                      if (!release.await(75, TimeUnit.SECONDS))
                        throw new IOException("benchmark stalled");
                    }
                    exchange.sendResponseHeaders(200, -1);
                  } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                  } finally {
                    slots.release();
                  }
                }
              });
      try {
        for (int i = 0; i < 8; i++) {
          occupied.add(
              pool.submit(
                  () -> {
                    try {
                      return send(proxy, "POST", UPLOAD).getStatus();
                    } catch (CapacityExceeded busy) {
                      ready.countDown();
                      return busy.status;
                    }
                  }));
        }
        assertTrue(ready.await(10, TimeUnit.SECONDS));
        int held = Math.min(maxUploads, 8);
        assertEquals(held, admission.snapshot().get(2).active());
        int accepted = 0;
        double[] times = new double[60];
        for (int i = -5; i < times.length; i++) {
          long clock = System.nanoTime();
          int status;
          try {
            status = send(proxy, "POST", UPLOAD).getStatus();
          } catch (CapacityExceeded busy) {
            status = new PublicErrors().handle(busy).getStatusCode().value();
          }
          if (i >= 0) times[i] = (System.nanoTime() - clock) / 1e6;
          assertEquals(503, status);
          for (String route : List.of(CREATE, RECONNECT, "/v1/runs/r1/cancel")) {
            int result = send(proxy, RECONNECT.equals(route) ? "GET" : "POST", route).getStatus();
            assertEquals(held == 8 ? 503 : 200, result);
            if (i >= 0 && result == 200) accepted++;
          }
        }
        System.out.println(
            "SAMPLES upload_rejection_ms limit=" + maxUploads + " " + Arrays.toString(times));
        Arrays.sort(times);
        System.out.printf(
            Locale.ROOT,
            "BENCH limit=%d occupied=%d upstreamUploads=%d rejectedLocally=%d otherSuccess=%d/180 "
                + "uploadRejectionP50=%.3fms uploadRejectionP95=%.3fms%n",
            maxUploads,
            held,
            uploads.get(),
            admission.snapshot().get(2).rejected(),
            accepted,
            times[29],
            times[56]);
        assertEquals(held == 8 ? 73 : 3, uploads.get());
        assertEquals(held == 8 ? 0 : 70, admission.snapshot().get(2).rejected());
      } finally {
        release.countDown();
        try {
          for (var response : occupied) {
            assertTrue(List.of(200, 503).contains(response.get(5, TimeUnit.SECONDS)));
          }
          assertTrue(admission.snapshot().stream().allMatch(c -> c.active() == 0));
        } finally {
          upstream.removeContext(context);
          proxy.shutdown();
        }
      }
    }
  }
}
