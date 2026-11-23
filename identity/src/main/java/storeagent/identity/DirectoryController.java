package storeagent.identity;

import java.util.Map;
import org.springframework.web.bind.annotation.*;

@RestController
class DirectoryController {
  private final Accounts accounts;

  DirectoryController(Accounts accounts) {
    this.accounts = accounts;
  }

  @GetMapping("/internal/actors/{id}")
  Map<String, Object> actor(@PathVariable int id) {
    Account a = accounts.findById(id).filter(u -> u.enabled).orElseThrow(PublicFailure::forbidden);
    return Map.of("id", a.id, "username", a.username, "role", a.role);
  }
}
