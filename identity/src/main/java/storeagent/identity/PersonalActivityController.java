package storeagent.identity;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/v1/me")
class PersonalActivityController {
  private final PlatformProjection projection;
  private final UsageService usage;

  PersonalActivityController(PlatformProjection projection, UsageService usage) {
    this.projection = projection;
    this.usage = usage;
  }

  @GetMapping("/notifications")
  NotificationPage notifications(
      @AuthenticationPrincipal Principal actor,
      @RequestParam(defaultValue = "20") int size,
      @RequestParam(required = false) String cursor) {
    return projection.notifications(actor.id(), size, cursor);
  }

  @PostMapping("/notifications/{id}/read")
  NotificationRead markRead(
      @AuthenticationPrincipal Principal actor,
      @PathVariable String id,
      @RequestBody JsonNode body) {
    if (!body.isObject() || !body.isEmpty()) throw PublicFailure.invalid("已读请求内容无效");
    return projection.markRead(actor.id(), id);
  }

  @GetMapping("/usage")
  UsageView usage(
      @AuthenticationPrincipal Principal actor, @RequestParam(defaultValue = "7") int days) {
    return usage.usage(actor.id(), days);
  }
}
