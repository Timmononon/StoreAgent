package storeagent.identity;

import java.time.Instant;
import java.util.Map;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/v1/admin/users")
class AdminController {
  private final UserAdministration users;
  private final AuditHistory history;

  AdminController(UserAdministration users, AuditHistory history) {
    this.users = users;
    this.history = history;
  }

  @GetMapping
  UserPage list(
      @RequestParam(defaultValue = "") String search,
      @RequestParam(defaultValue = "0") int page,
      @RequestParam(defaultValue = "25") int size) {
    return users.list(search.strip(), page, size);
  }

  @PatchMapping("/{id}")
  UserView change(
      @AuthenticationPrincipal Principal p, @PathVariable int id, @RequestBody UserChange change) {
    return users.change(p, id, change);
  }

  @GetMapping("/audit-events")
  AuditPage audit(
      @RequestParam(name = "target_id", required = false) Integer target,
      @RequestParam(name = "actor_id", required = false) Integer actor,
      @RequestParam(required = false) String operation,
      @RequestParam(required = false) Instant from,
      @RequestParam(required = false) Instant until,
      @RequestParam(required = false) String cursor,
      @RequestParam(defaultValue = "25") int size) {
    return history.list(target, actor, operation, from, until, cursor, size);
  }

  @GetMapping("/{id}/limits")
  LimitPolicy limits(@PathVariable int id) {
    return users.limits(id);
  }

  @PutMapping("/{id}/limits")
  LimitPolicy replaceLimits(
      @AuthenticationPrincipal Principal p, @PathVariable int id, @RequestBody LimitPolicy policy) {
    return users.replaceLimits(p, id, policy);
  }

  record PasswordReset(String password) {
    @Override
    public String toString() {
      return "PasswordReset[redacted]";
    }
  }

  @PostMapping("/{id}/reset-password")
  Map<String, Boolean> reset(
      @AuthenticationPrincipal Principal p, @PathVariable int id, @RequestBody PasswordReset body) {
    users.reset(p, id, body.password());
    return Map.of("ok", true);
  }
}
