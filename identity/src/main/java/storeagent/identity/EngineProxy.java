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
  private final String engine;
  private final HttpClient client =
      HttpClient.newBuilder()
          .version(HttpClient.Version.HTTP_1_1)
          .followRedirects(HttpClient.Redirect.NEVER)
          .connectTimeout(Duration.ofSeconds(3))
          .build();

  EngineProxy(
      Tokens tokens, JdbcTemplate sql, PublicApiSpec spec, @Value("${ENGINE_PORT}") int port) {
    this.tokens = tokens;
    this.spec = spec;
    this.sql = sql;
    this.engine = "http://127.0.0.1:" + port;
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
    if (path.equals("/health/ready")) sql.queryForObject("SELECT 1", Integer.class);
    URI uri =
        URI.create(engine + path + (rq.getQueryString() == null ? "" : "?" + rq.getQueryString()));
    var b = HttpRequest.newBuilder(uri);
    for (String header :
        List.of(
            "Content-Type", "Accept", "Last-Event-ID", "X-Request-ID", "If-None-Match", "Range")) {
      String value = rq.getHeader(header);
      if (value != null) b.header(header, value);
    }
    if (actor != null) b.header("Authorization", "Bearer " + tokens.internal(actor));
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
    } catch (IOException ex) {
      throw new PublicFailure(502, "UPSTREAM_UNAVAILABLE", "Agent 服务暂时不可用");
    }
    try (InputStream in = upstream.body()) {
      rs.setStatus(upstream.statusCode());
      for (String h :
          List.of(
              "Content-Type",
              "Cache-Control",
              "Content-Disposition",
              "Content-Range",
              "ETag",
              "Retry-After",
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
      int n;
      while ((n = in.read(buf)) != -1) {
        rs.getOutputStream().write(buf, 0, n);
        if (stream) rs.flushBuffer();
      }
    }
  }
}
