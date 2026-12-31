package storeagent.identity;

import jakarta.servlet.http.*;
import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
class EngineProxy {
  private final Tokens tokens;
  private final PublicApiSpec spec;
  private final JdbcTemplate sql;
  private final EngineAdmission admission;
  private final AccountLimits limits;
  private final Duration responseTimeout;
  private final String engine;
  private final HttpClient client =
      HttpClient.newBuilder()
          .version(HttpClient.Version.HTTP_1_1)
          .followRedirects(HttpClient.Redirect.NEVER)
          .proxy(HttpClient.Builder.NO_PROXY)
          .connectTimeout(Duration.ofSeconds(3))
          .build();

  EngineProxy(
      Tokens tokens,
      JdbcTemplate sql,
      PublicApiSpec spec,
      @Value("${ENGINE_PORT}") int port,
      EngineAdmission admission,
      AccountLimits limits,
      @Value("${ENGINE_RESPONSE_TIMEOUT:90s}") Duration responseTimeout) {
    this.tokens = tokens;
    this.spec = spec;
    this.sql = sql;
    this.admission = admission;
    this.limits = limits;
    if (responseTimeout.isNegative() || responseTimeout.isZero())
      throw new IllegalArgumentException("Invalid engine response timeout");
    this.responseTimeout = responseTimeout;
    this.engine = "http://127.0.0.1:" + port;
  }

  @jakarta.annotation.PreDestroy
  void shutdown() {
    client.shutdownNow();
  }

  @RequestMapping({
    "/v1/**",
    "/documents",
    "/documents/**",
    "/health/live",
    "/health/ready",
    "/docs",
    "/redoc",
    "/openapi.json"
  })
  void forward(
      HttpServletRequest rq, HttpServletResponse rs, @AuthenticationPrincipal Principal actor)
      throws IOException {
    String path = rq.getRequestURI();
    // Match the decoded path just like the engine. Forward the original encoded URI unchanged.
    try (var lease = admission.acquire(rq.getMethod(), URI.create(path).getPath())) {
      transfer(rq, rs, actor, path, lease);
    }
  }

  private void transfer(
      HttpServletRequest rq,
      HttpServletResponse rs,
      Principal actor,
      String path,
      EngineAdmission.Lease lease)
      throws IOException {
    if (path.equals("/health/ready")) sql.queryForObject("SELECT 1", Integer.class);
    URI uri =
        URI.create(engine + path + (rq.getQueryString() == null ? "" : "?" + rq.getQueryString()));
    var b = HttpRequest.newBuilder(uri);
    if (lease.metered()) b.timeout(responseTimeout);
    for (String header :
        List.of(
            "Content-Type", "Accept", "Last-Event-ID", "X-Request-ID", "If-None-Match", "Range")) {
      String value = rq.getHeader(header);
      if (value != null) b.header(header, value);
    }
    if (actor != null) {
      LimitPolicy policy = lease.needsLimits() ? limits.read(actor.id()) : LimitPolicy.DEFAULT;
      b.header("Authorization", "Bearer " + tokens.internal(actor, policy));
    }
    var body =
        (rq.getContentLengthLong() > 0 || rq.getHeader("Transfer-Encoding") != null)
            ? HttpRequest.BodyPublishers.ofInputStream(
                () -> {
                  try {
                    return rq.getInputStream();
                  } catch (IOException ex) {
                    throw new UncheckedIOException(ex);
                  }
                })
            : HttpRequest.BodyPublishers.noBody();
    HttpResponse<InputStream> upstream;
    try {
      upstream =
          client.send(
              b.method(rq.getMethod(), body).build(), HttpResponse.BodyHandlers.ofInputStream());
    } catch (InterruptedException ex) {
      Thread.currentThread().interrupt();
      throw PublicFailure.unavailable();
    } catch (HttpTimeoutException ex) {
      throw new PublicFailure(504, "UPSTREAM_TIMEOUT", "等待 Agent 响应超时");
    } catch (IOException ex) {
      throw new PublicFailure(502, "UPSTREAM_UNAVAILABLE", "Agent 服务暂时不可用");
    }
    try (InputStream in = upstream.body();
        var idle = new BodyIdleTimeout(in, lease.metered() ? responseTimeout : null)) {
      rs.setStatus(upstream.statusCode());
      for (String h :
          List.of(
              "Content-Type",
              "Cache-Control",
              "Content-Disposition",
              "Content-Range",
              "ETag",
              "Retry-After",
              "RateLimit-Limit",
              "RateLimit-Remaining",
              "RateLimit-Reset",
              "WWW-Authenticate",
              "X-Request-ID",
              "X-Run-ID",
              "X-Thread-Version",
              "X-Accel-Buffering"))
        upstream.headers().firstValue(h).ifPresent(val -> rs.setHeader(h, val));
      if (path.equals("/openapi.json")
          && rq.getMethod().equals("GET")
          && upstream.statusCode() == 200) {
        spec.write(in, rs.getOutputStream());
        return;
      }
      boolean stream =
          upstream.headers().firstValue("Content-Type").orElse("").startsWith("text/event-stream");
      if (stream) rs.flushBuffer();
      byte[] buf = new byte[16384];
      while (true) {
        int n;
        try {
          n = in.read(buf);
        } catch (IOException readFailure) {
          if (!idle.expired) throw readFailure;
          n = -1;
        }
        if (n == -1) {
          // An established SSE stream must end without a fabricated error or terminal Event.
          if (idle.expired && !rs.isCommitted()) {
            rs.resetBuffer();
            throw new PublicFailure(504, "UPSTREAM_TIMEOUT", "Agent 响应中断");
          }
          return;
        }
        idle.progress();
        rs.getOutputStream().write(buf, 0, n);
        if (stream) rs.flushBuffer();
      }
    }
  }

  /**
   * HttpClient.ofInputStream completes at the headers. Protect idle reads separately. A single
   * virtual timer belongs to this response, regardless of its chunk count.
   */
  private static final class BodyIdleTimeout implements AutoCloseable {
    private final Thread timer;
    private volatile long lastProgress = System.nanoTime();
    private volatile boolean expired;

    BodyIdleTimeout(InputStream in, Duration timeout) {
      timer =
          timeout == null
              ? null
              : Thread.ofVirtual()
                  .name("engine-body-idle")
                  .start(() -> watch(in, timeout.toNanos()));
    }

    private void watch(InputStream in, long timeoutNanos) {
      try {
        long remaining;
        while ((remaining = timeoutNanos - (System.nanoTime() - lastProgress)) > 0) {
          Thread.sleep(Duration.ofNanos(remaining));
        }
        expired = true;
        in.close();
      } catch (InterruptedException finished) {
        Thread.currentThread().interrupt();
      } catch (IOException alreadyClosed) {
        // The transfer also owns and closes the stream on disconnect.
      }
    }

    void progress() {
      if (timer != null) lastProgress = System.nanoTime();
    }

    @Override
    public void close() {
      if (timer != null) timer.interrupt();
    }
  }
}
