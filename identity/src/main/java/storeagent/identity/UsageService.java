package storeagent.identity;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.annotation.PreDestroy;
import java.time.*;
import java.util.concurrent.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Coalesce reads of one committed window. Neither the request nor its credentials enter a task. */
@Service
class UsageService {
  private final PlatformProjection projection;
  private final UsageCache cache;
  private final Clock clock;
  private final boolean useCache;
  private final long waitNanos;
  private final ThreadPoolExecutor workers;
  private final ConcurrentMap<UsageWindow, CompletableFuture<UsageView>> pending =
      new ConcurrentHashMap<>();
  private final Counter joined, rejected, timedOut;
  private final Timer aggregation;

  @Autowired
  UsageService(
      PlatformProjection projection,
      UsageCache cache,
      MeterRegistry meters,
      @Value("${USAGE_CACHE_ENABLED:true}") boolean useCache,
      @Value("${USAGE_QUERY_WORKERS:4}") int parallelism,
      @Value("${USAGE_QUERY_QUEUE:16}") int backlog,
      @Value("${USAGE_QUERY_TIMEOUT:4s}") Duration wait) {
    this(projection, cache, meters, useCache, parallelism, backlog, wait, Clock.systemUTC());
  }

  UsageService(
      PlatformProjection projection,
      UsageCache cache,
      MeterRegistry meters,
      boolean useCache,
      int parallelism,
      int backlog,
      Duration wait,
      Clock clock) {
    if (parallelism < 1
        || parallelism > 32
        || backlog < 1
        || backlog > 256
        || wait.isNegative()
        || wait.isZero()
        || wait.compareTo(Duration.ofSeconds(30)) > 0)
      throw new IllegalArgumentException("Invalid usage query limits");
    this.projection = projection;
    this.cache = cache;
    this.clock = clock.withZone(ZoneId.of("Asia/Shanghai"));
    this.useCache = useCache;
    this.waitNanos = wait.toNanos();
    workers =
        new ThreadPoolExecutor(
            parallelism,
            parallelism,
            30,
            TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(backlog),
            Thread.ofPlatform()
                .daemon()
                .inheritInheritableThreadLocals(false)
                .name("usage-query-", 0)
                .factory(),
            new ThreadPoolExecutor.AbortPolicy());
    workers.allowCoreThreadTimeOut(true);
    joined = meters.counter("storeagent.usage.joined");
    rejected = meters.counter("storeagent.usage.rejected");
    timedOut = meters.counter("storeagent.usage.timeouts");
    aggregation = meters.timer("storeagent.usage.aggregate");
    meters.gauge("storeagent.usage.active", workers, ThreadPoolExecutor::getActiveCount);
    meters.gauge("storeagent.usage.queued", workers.getQueue(), BlockingQueue::size);
    meters.gauge("storeagent.usage.pending", pending, ConcurrentMap::size);
  }

  UsageView usage(int owner, int days) {
    if (days < 1 || days > 90) throw PublicFailure.invalid("统计天数须在 1 到 90 之间");
    LocalDate today = LocalDate.now(clock);
    // Never move the caller's uncommitted view to another thread or into a shared cache.
    if (TransactionSynchronizationManager.isActualTransactionActive())
      return projection.loadUsage(owner, days, today);

    int width = days <= 7 ? 7 : days <= 30 ? 30 : 90;
    var window =
        new UsageWindow(
            owner,
            projection.tenant(),
            projection.enabled(),
            today,
            width,
            projection.usageRevision(owner));
    var mine = new CompletableFuture<UsageView>();
    var shared = pending.putIfAbsent(window, mine);
    if (shared == null) {
      shared = mine;
      long start = System.nanoTime();
      try {
        workers.execute(() -> load(window, mine, start));
      } catch (RejectedExecutionException full) {
        rejected.increment();
        pending.remove(window, mine);
        mine.completeExceptionally(new CapacityExceeded());
      }
    } else {
      joined.increment();
    }

    try {
      // A timeout belongs to this waiter, never to all callers sharing the same result.
      return shared.get(waitNanos, TimeUnit.NANOSECONDS).first(days);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw PublicFailure.unavailable();
    } catch (TimeoutException timeout) {
      timedOut.increment();
      throw new CapacityExceeded();
    } catch (ExecutionException failed) {
      if (failed.getCause() instanceof org.springframework.transaction.TransactionException)
        throw PublicFailure.unavailable();
      if (failed.getCause() instanceof RuntimeException failure) throw failure;
      if (failed.getCause() instanceof Error error) throw error;
      throw new IllegalStateException(failed.getCause());
    }
  }

  private void load(UsageWindow w, CompletableFuture<UsageView> result, long started) {
    try {
      if (System.nanoTime() - started >= waitNanos) throw new CapacityExceeded();
      String scope = useCache ? cache.scope(w) : null;
      UsageView view = null;
      if (useCache) {
        try {
          view = cache.read(w, scope);
        } catch (DataAccessException unavailable) {
          // The cache recorded the read failure. Don't spend another Redis timeout on a SET.
          scope = null;
        }
      }
      if (view == null) {
        if (System.nanoTime() - started >= waitNanos) throw new CapacityExceeded();
        view = aggregation.record(() -> projection.loadUsage(w.owner(), w.days(), w.today()));
        if (scope != null && System.nanoTime() - started < waitNanos) cache.write(scope, view);
      }
      result.complete(view);
    } catch (RuntimeException | Error failure) {
      result.completeExceptionally(failure);
      if (failure instanceof Error error) throw error;
    } finally {
      pending.remove(w, result);
    }
  }

  @PreDestroy
  void close() {
    workers.shutdownNow();
    pending.forEach((key, task) -> task.completeExceptionally(PublicFailure.unavailable()));
    pending.clear();
  }
}
