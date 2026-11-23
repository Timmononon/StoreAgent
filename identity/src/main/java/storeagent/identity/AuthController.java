package storeagent.identity;

import jakarta.servlet.http.*;
import java.time.Duration;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

record Credentials(String username, String password, String role, String admin_code) {
  @Override
  public String toString() {
    return "Credentials[redacted]";
  }
}

@RestController
@RequestMapping("/auth")
class AuthController {
  private final Sessions sessions;
  private final AbuseLimits limits;
  private final String cookie, sameSite;
  private final boolean secure;
  private final int days;

  AuthController(
      Sessions sessions,
      AbuseLimits limits,
      @Value("${AUTH_REFRESH_COOKIE_NAME:supermew_refresh}") String cookie,
      @Value("${AUTH_REFRESH_COOKIE_SAMESITE:lax}") String sameSite,
      @Value("${AUTH_REFRESH_COOKIE_SECURE:true}") boolean secure,
      @Value("${JWT_REFRESH_EXPIRE_DAYS:7}") int days) {
    this.sessions = sessions;
    this.limits = limits;
    this.cookie = cookie;
    this.sameSite = sameSite;
    this.secure = secure;
    this.days = days;
  }

  private String raw(HttpServletRequest r) {
    if (r.getCookies() != null)
      for (Cookie c : r.getCookies()) if (cookie.equals(c.getName())) return c.getValue();
    return null;
  }

  private void set(HttpServletResponse res, String raw, Duration maxAge) {
    res.addHeader(
        HttpHeaders.SET_COOKIE,
        ResponseCookie.from(cookie, raw)
            .path("/auth")
            .httpOnly(true)
            .secure(secure)
            .sameSite(sameSite)
            .maxAge(maxAge)
            .build()
            .toString());
  }

  private Map<String, String> grant(HttpServletResponse res, Grant g) {
    set(res, g.refresh(), Duration.ofDays(days));
    return Map.of(
        "access_token",
        g.access(),
        "token_type",
        "bearer",
        "username",
        g.principal().username(),
        "role",
        g.principal().role());
  }

  @PostMapping("/register")
  Map<String, String> register(
      @RequestBody Credentials c, HttpServletRequest req, HttpServletResponse res) {
    String name = Sessions.name(c.username());
    limits.username(req, "register", name, 5, 3600);
    return grant(res, sessions.register(name, c.password(), c.role(), c.admin_code()));
  }

  @PostMapping("/login")
  Map<String, String> login(
      @RequestBody Credentials c, HttpServletRequest req, HttpServletResponse res) {
    String name = Sessions.name(c.username());
    limits.username(req, "login", name, 10, 60);
    return grant(res, sessions.login(name, c.password()));
  }

  @PostMapping("/refresh")
  Map<String, String> refresh(HttpServletRequest req, HttpServletResponse res) {
    var g = sessions.rotate(raw(req));
    if (g.isEmpty()) {
      set(res, "", Duration.ZERO);
      throw PublicFailure.unauthorized();
    }
    return grant(res, g.get());
  }

  @GetMapping("/me")
  Map<String, String> me(@AuthenticationPrincipal Principal p) {
    return Map.of("username", p.username(), "role", p.role());
  }

  @PostMapping("/logout")
  Map<String, Object> logout(HttpServletRequest req, HttpServletResponse res) {
    int count = sessions.logout(raw(req));
    set(res, "", Duration.ZERO);
    return Map.of("message", "已退出登录", "revoked_count", count);
  }

  @PostMapping("/logout-all")
  Map<String, Object> logoutAll(@AuthenticationPrincipal Principal p, HttpServletResponse res) {
    int count = sessions.logoutAll(p.id());
    set(res, "", Duration.ZERO);
    return Map.of("message", "已退出所有设备", "revoked_count", count);
  }
}
