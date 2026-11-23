package storeagent.identity;

import java.util.Map;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/v1/admin/users")
class AdminController {
  private final UserAdministration users;

  AdminController(UserAdministration users) {
    this.users = users;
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
