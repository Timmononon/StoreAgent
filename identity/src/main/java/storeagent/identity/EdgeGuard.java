package storeagent.identity;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.*;
import java.net.URI;
import java.util.*;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

class EdgeGuard extends OncePerRequestFilter {
  private static final int LIMIT = 16 * 1024;
  private final Sessions sessions;
  private final AbuseLimits limits;
  private final ObjectMapper json;
  private final int directoryPort;
  private final String directoryKey;
  private final String metricsKey;
  private final Set<String> origins;

  EdgeGuard(
      Sessions s,
      AbuseLimits l,
      ObjectMapper j,
      int port,
      String key,
      String metricsKey,
      Set<String> origins) {
    sessions = s;
    limits = l;
    json = j;
    directoryPort = port;
    directoryKey = key;
    if (!metricsKey.isEmpty() && (!metricsKey.matches("[!-~]{32,256}") || metricsKey.equals(key)))
      throw new IllegalStateException("Invalid separate metrics credential");
    this.metricsKey = metricsKey;
    this.origins = origins;
  }

  static void error(HttpServletResponse r, ObjectMapper mapper, PublicFailure e)
      throws IOException {
    if (r.isCommitted()) return;
    r.setStatus(e.status);
    r.setContentType("application/json");
    r.setCharacterEncoding("UTF-8");
    r.setHeader("Cache-Control", "no-store");
    if (e.status == 401) r.setHeader("WWW-Authenticate", "Bearer");
    if (e instanceof Throttled t) r.setHeader("Retry-After", String.valueOf(t.retry));
    mapper.writeValue(r.getOutputStream(), e.body());
  }

  private static String origin(String raw, boolean referer) {
    if (raw == null) return null;
    try {
      URI u = URI.create(raw);
      if (u.getHost() == null
          || u.getUserInfo() != null
          || !Set.of("http", "https").contains(u.getScheme())
          || (!referer
              && (!u.getRawPath().isEmpty()
                  || u.getRawQuery() != null
                  || u.getRawFragment() != null))) return null;
      int p = u.getPort();
      String scheme = u.getScheme();
      return scheme
          + "://"
          + u.getHost().toLowerCase(Locale.ROOT)
          + (p < 0 || p == 80 && scheme.equals("http") || p == 443 && scheme.equals("https")
              ? ""
              : ":" + p);
    } catch (RuntimeException bad) {
      return null;
    }
  }

  private void originGuard(HttpServletRequest r) {
    String supplied = r.getHeader("Origin");
    String ref = r.getHeader("Referer");
    if (supplied == null && ref == null) {
      if ("cross-site".equalsIgnoreCase(r.getHeader("Sec-Fetch-Site")))
        throw PublicFailure.forbidden();
      return;
    }
    String candidate = origin(supplied == null ? ref : supplied, supplied == null);
    if (candidate == null
        || (!candidate.equals(origin(r.getRequestURL().toString(), true))
            && !origins.contains(candidate))) throw PublicFailure.forbidden();
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest req, HttpServletResponse res, FilterChain chain)
      throws ServletException, IOException {
    String p =
        org.springframework.web.util.UrlPathHelper.defaultInstance.getPathWithinApplication(req);
    boolean directory = p.startsWith("/internal/");
    try {
      if (directory || req.getLocalPort() == directoryPort) {
        boolean metrics = p.equals("/internal/metrics/prometheus");
        boolean allowed =
            metrics
                ? !metricsKey.isEmpty()
                    && Tokens.equal("Bearer " + metricsKey, req.getHeader("Authorization"))
                : p.startsWith("/internal/actors/")
                    && Tokens.equal(directoryKey, req.getHeader("X-Directory-Key"));
        if (!directory
            || req.getLocalPort() != directoryPort
            || !req.getMethod().equals("GET")
            || !allowed) throw new PublicFailure(404, "NOT_FOUND", "接口不存在");
        res.setHeader("Cache-Control", "no-store");
        chain.doFilter(req, res);
        return;
      }
      boolean account =
          p.startsWith("/auth/") || p.startsWith("/v1/admin/users") || p.startsWith("/v1/me/");
      // Operators must still be able to diagnose a Redis outage with a valid access token.
      if (p.startsWith("/v1/admin/operations/")) res.setHeader("Cache-Control", "no-store");
      if (account) {
        res.setHeader("Cache-Control", "no-store");
        if (!Set.of("GET", "HEAD", "OPTIONS").contains(req.getMethod())) {
          originGuard(req);
          if (req.getContentLengthLong() > LIMIT)
            throw new PublicFailure(413, "INVALID_REQUEST", "请求体太大");
          boolean needsJson =
              p.equals("/auth/register")
                  || p.equals("/auth/login")
                  || p.startsWith("/v1/admin/users")
                  || p.startsWith("/v1/me/");
          if (needsJson
              && (req.getContentType() == null
                  || !MediaType.APPLICATION_JSON.isCompatibleWith(
                      MediaType.parseMediaType(req.getContentType()))))
            throw new PublicFailure(415, "INVALID_REQUEST", "需要 JSON 请求");
          limits.source(req);
          byte[] bytes = req.getInputStream().readNBytes(LIMIT + 1);
          if (bytes.length > LIMIT) throw new PublicFailure(413, "INVALID_REQUEST", "请求体太大");
          req = new BodyRequest(req, bytes);
        } else limits.source(req);
      }
      String bearer = req.getHeader("Authorization");
      if (bearer != null
          && !(Set.of("/auth/login", "/auth/register", "/auth/refresh", "/auth/logout")
              .contains(p))) {
        if (!bearer.startsWith("Bearer ") || bearer.length() > 8192)
          throw PublicFailure.unauthorized();
        var actor = sessions.authenticate(bearer.substring(7));
        var auth =
            new UsernamePasswordAuthenticationToken(
                actor, null, List.of(new SimpleGrantedAuthority("ROLE_" + actor.role())));
        SecurityContextHolder.getContext().setAuthentication(auth);
      }
      chain.doFilter(req, res);
    } catch (PublicFailure err) {
      error(res, json, err);
    } catch (org.springframework.dao.DataAccessException err) {
      error(res, json, PublicFailure.unavailable());
    } catch (org.springframework.http.InvalidMediaTypeException bad) {
      error(res, json, PublicFailure.invalid("无效的内容类型"));
    }
  }

  private static class BodyRequest extends HttpServletRequestWrapper {
    final byte[] bytes;

    BodyRequest(HttpServletRequest request, byte[] bytes) {
      super(request);
      this.bytes = bytes;
    }

    @Override
    public ServletInputStream getInputStream() {
      var in = new ByteArrayInputStream(bytes);
      return new ServletInputStream() {
        public boolean isFinished() {
          return in.available() == 0;
        }

        public boolean isReady() {
          return true;
        }

        public void setReadListener(ReadListener listener) {
          throw new UnsupportedOperationException();
        }

        public int read() {
          return in.read();
        }

        public int read(byte[] b, int off, int len) {
          return in.read(b, off, len);
        }
      };
    }
  }
}
