package storeagent.identity;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

record OperationsOverview(
    Instant checked_at,
    Boolean rerank_enabled,
    List<ServiceView> services,
    List<CapacityView> capacities) {}

@RestController
class OperationsController {
  private final OperationsService probes;
  private final EngineAdmission admission;
  private final ReentrantLock refresh = new ReentrantLock();
  private HealthSnapshot cached;
  private long expires;

  OperationsController(OperationsService probes, EngineAdmission admission) {
    this.probes = probes;
    this.admission = admission;
  }

  @GetMapping("/v1/admin/operations/overview")
  OperationsOverview overview() {
    // Share one bounded round of probes across operators. Never cache identities or permits.
    refresh.lock();
    try {
      if (cached == null || System.nanoTime() - expires >= 0) {
        cached = probes.collect();
        expires = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
      }
      return new OperationsOverview(
          cached.checkedAt(), cached.rerankEnabled(), cached.services(), admission.snapshot());
    } finally {
      refresh.unlock();
    }
  }
}
