package storeagent.identity;

import io.micrometer.core.instrument.*;
import io.micrometer.core.instrument.binder.MeterBinder;
import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.LongAdder;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

record CapacityView(String kind, int active, int limit, long rejected) {}

class CapacityExceeded extends PublicFailure {
  CapacityExceeded() {
    super(503, "CAPACITY_EXCEEDED", "当前请求较多，请稍后重试");
  }
}

/** Bounds open proxy connections, independently of Redis windows and durable Run execution. */
@Component
class EngineAdmission implements MeterBinder {
  private static final Pattern CREATE = Pattern.compile("/v1/threads/[^/]+/runs(?:/stream)?/?");
  private static final Pattern RECONNECT = Pattern.compile("/v1/runs/[^/]+/stream/?");
  private static final Pattern UPLOAD = Pattern.compile("/documents/upload/async/?");

  private static class Pool {
    final String kind;
    final Semaphore permits;
    final int limit;
    final LongAdder rejected = new LongAdder();

    Pool(String kind, int limit) {
      if (limit < 1 || limit > 10000)
        throw new IllegalArgumentException("Invalid capacity for " + kind);
      this.kind = kind;
      this.limit = limit;
      permits = new Semaphore(limit);
    }

    CapacityView snapshot() {
      return new CapacityView(kind, limit - permits.availablePermits(), limit, rejected.sum());
    }
  }

  static final class Lease implements AutoCloseable {
    private Pool pool;
    private final boolean delegatedLimits;

    private Lease(Pool pool, boolean delegatedLimits) {
      this.pool = pool;
      this.delegatedLimits = delegatedLimits;
      if (pool != null && !pool.permits.tryAcquire()) {
        pool.rejected.increment();
        throw new CapacityExceeded();
      }
    }

    boolean metered() {
      return pool != null;
    }

    boolean needsLimits() {
      return delegatedLimits;
    }

    @Override
    public void close() {
      if (pool == null) return;
      pool.permits.release();
      pool = null;
    }
  }

  private final Pool create, reconnect, upload;

  EngineAdmission(
      @Value("${ENGINE_MAX_RUN_CREATES:20}") int create,
      @Value("${ENGINE_MAX_RECONNECTS:10}") int reconnect,
      @Value("${ENGINE_MAX_UPLOADS:3}") int upload) {
    this.create = new Pool("run_create", create);
    this.reconnect = new Pool("run_reconnect", reconnect);
    this.upload = new Pool("upload", upload);
  }

  Lease acquire(String method, String path) {
    if ("POST".equals(method)) {
      if (CREATE.matcher(path).matches()) return new Lease(create, true);
      if (UPLOAD.matcher(path).matches()) return new Lease(upload, true);
    } else if ("GET".equals(method) && RECONNECT.matcher(path).matches()) {
      return new Lease(reconnect, false);
    }
    return new Lease(null, false);
  }

  List<CapacityView> snapshot() {
    return List.of(create.snapshot(), reconnect.snapshot(), upload.snapshot());
  }

  @Override
  public void bindTo(MeterRegistry registry) {
    for (Pool pool : List.of(create, reconnect, upload)) {
      Gauge.builder("storeagent.proxy.active", pool, p -> p.limit - p.permits.availablePermits())
          .tag("kind", pool.kind)
          .register(registry);
      Gauge.builder("storeagent.proxy.capacity", pool, p -> p.limit)
          .tag("kind", pool.kind)
          .register(registry);
      FunctionCounter.builder("storeagent.proxy.rejected", pool, p -> p.rejected.sum())
          .tag("kind", pool.kind)
          .register(registry);
    }
  }
}
