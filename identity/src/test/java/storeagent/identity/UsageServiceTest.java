package storeagent.identity;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.stream.IntStream;
import org.junit.jupiter.api.*;
import org.springframework.dao.DataAccessResourceFailureException;

class UsageServiceTest {
  private static final Clock AT =
      Clock.fixed(Instant.parse("2026-12-31T16:00:00Z"), ZoneOffset.UTC);
  private static final LocalDate TODAY = LocalDate.of(2027, 1, 1);
  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
  private final PlatformProjection db = mock(PlatformProjection.class);
  private final UsageCache cache = mock(UsageCache.class);
  private final ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor();
  private final CountDownLatch entered = new CountDownLatch(1);
  private final CountDownLatch release = new CountDownLatch(1);
  private UsageService service;

  @BeforeEach
  void setup() {
    when(db.tenant()).thenReturn("default");
    when(cache.scope(any())).thenReturn("scope");
  }

  @AfterEach
  void close() {
    release.countDown();
    if (service != null) service.close();
    callers.shutdownNow();
    callers.close();
    meters.close();
  }

  private static UsageView chart(int days, int n) {
    return new UsageView(
        false,
        TODAY.minusDays(days),
        AT.instant(),
        IntStream.range(0, days)
            .mapToObj(i -> new DailyUsage(TODAY.minusDays(i), n, 0, 0))
            .toList());
  }

  private void block(int owner, int width) {
    when(db.loadUsage(owner, width, TODAY))
        .thenAnswer(
            call -> {
              entered.countDown();
              assertTrue(release.await(8, TimeUnit.SECONDS));
              return chart(width, owner);
            });
  }

  private void waitFor(String name, int n) {
    var meter = meters.get("storeagent.usage." + name);
    await()
        .atMost(Duration.ofSeconds(3))
        .until(
            () ->
                switch (name) {
                  case "pending", "queued" -> meter.gauge().value() == n;
                  default -> meter.counter().count() == n;
                });
  }

  @Test
  void thirtyTwoReadersShareOneLoadWithoutHoldingOtherOwnersOrLeakingTheirRows() throws Exception {
    service = new UsageService(db, cache, meters, true, 2, 4, Duration.ofSeconds(6), AT);
    block(3, 30);
    when(db.loadUsage(7, 30, TODAY)).thenReturn(chart(30, 7));
    var results = new ArrayList<Future<UsageView>>();
    for (int i = 0; i < 32; i++) {
      int days = 8 + i % 23;
      results.add(callers.submit(() -> service.usage(3, days)));
    }
    assertTrue(entered.await(2, TimeUnit.SECONDS));
    waitFor("joined", 31);
    assertEquals(chart(30, 7), service.usage(7, 30));
    release.countDown();
    for (int i = 0; i < results.size(); i++) {
      UsageView result = results.get(i).get(3, TimeUnit.SECONDS);
      assertEquals(chart(30, 3).first(8 + i % 23), result);
      assertThrows(UnsupportedOperationException.class, () -> result.days().clear());
    }
    verify(db, times(1)).loadUsage(3, 30, TODAY);
    waitFor("pending", 0);
  }

  @Test
  void anOldReadFinishingAfterACommitCanOnlyFillItsOwnRevision() throws Exception {
    service = new UsageService(db, cache, meters, true, 2, 2, Duration.ofSeconds(6), AT);
    var revision = new AtomicLong();
    when(db.usageRevision(1)).thenAnswer(call -> revision.get());
    when(cache.scope(any()))
        .thenAnswer(call -> "key-" + call.<UsageWindow>getArgument(0).revision());
    var stored = new ConcurrentHashMap<String, UsageView>();
    doAnswer(call -> stored.put(call.getArgument(0), call.getArgument(1)))
        .when(cache)
        .write(any(), any());
    when(cache.read(any(), anyString())).thenAnswer(call -> stored.get(call.getArgument(1)));
    when(db.loadUsage(1, 7, TODAY))
        .thenAnswer(
            call -> {
              if (revision.get() == 0) {
                entered.countDown();
                assertTrue(release.await(8, TimeUnit.SECONDS));
                return chart(7, 1);
              }
              return chart(7, 2);
            });
    Future<UsageView> first = callers.submit(() -> service.usage(1, 7));
    assertTrue(entered.await(2, TimeUnit.SECONDS));
    revision.incrementAndGet();
    assertEquals(chart(7, 2), service.usage(1, 7));
    release.countDown();
    assertEquals(chart(7, 1), first.get(3, TimeUnit.SECONDS));
    waitFor("pending", 0);
    assertEquals(chart(7, 2), service.usage(1, 7));
    assertEquals(chart(7, 1), stored.get("key-0"));
    assertEquals(chart(7, 2), stored.get("key-1"));
    verify(db, times(2)).loadUsage(1, 7, TODAY);
  }

  @Test
  void fullQueueRejectsOneOwnerAndRecoversWithoutRunningOnTheRequestThread() throws Exception {
    service = new UsageService(db, cache, meters, false, 1, 1, Duration.ofSeconds(6), AT);
    block(1, 7);
    when(db.loadUsage(2, 7, TODAY)).thenReturn(chart(7, 2));
    when(db.loadUsage(3, 7, TODAY)).thenReturn(chart(7, 3));
    Future<UsageView> one = callers.submit(() -> service.usage(1, 7));
    assertTrue(entered.await(2, TimeUnit.SECONDS));
    Future<UsageView> two = callers.submit(() -> service.usage(2, 7));
    waitFor("queued", 1);
    assertThrows(CapacityExceeded.class, () -> service.usage(3, 7));
    verify(db, never()).loadUsage(3, 7, TODAY);
    release.countDown();
    assertEquals(chart(7, 1), one.get(3, TimeUnit.SECONDS));
    assertEquals(chart(7, 2), two.get(3, TimeUnit.SECONDS));
    assertEquals(chart(7, 3), service.usage(3, 7));
    verifyNoInteractions(cache);
    waitFor("pending", 0);
    waitFor("rejected", 1);
  }

  @Test
  void interruptedWaiterDoesNotCancelOtherReaders() throws Exception {
    service = new UsageService(db, cache, meters, true, 1, 1, Duration.ofSeconds(6), AT);
    block(1, 7);
    Future<UsageView> first = callers.submit(() -> service.usage(1, 7));
    assertTrue(entered.await(2, TimeUnit.SECONDS));
    var result = new CompletableFuture<Boolean>();
    var waiter =
        Thread.startVirtualThread(
            () -> {
              try {
                service.usage(1, 7);
                result.complete(false);
              } catch (PublicFailure failure) {
                result.complete(failure.status == 503 && Thread.currentThread().isInterrupted());
              }
            });
    waitFor("joined", 1);
    waiter.interrupt();
    assertTrue(result.get(2, TimeUnit.SECONDS));
    release.countDown();
    assertEquals(chart(7, 1), first.get(2, TimeUnit.SECONDS));
    verify(db).loadUsage(1, 7, TODAY);
  }

  @Test
  void aBlockedLoadHasABoundedWaitAndIsRemovedWhenItFinishes() {
    service = new UsageService(db, cache, meters, true, 1, 1, Duration.ofMillis(450), AT);
    block(1, 7);
    assertThrows(CapacityExceeded.class, () -> service.usage(1, 7));
    assertEquals(0, entered.getCount());
    waitFor("timeouts", 1);
    release.countDown();
    waitFor("pending", 0);
    assertEquals(chart(7, 1), service.usage(1, 7));
  }

  @Test
  void workersDoNotRetainTheFirstCallersInheritableContext() {
    service = new UsageService(db, cache, meters, false, 1, 1, Duration.ofSeconds(3), AT);
    var context = new InheritableThreadLocal<String>();
    when(db.loadUsage(anyInt(), eq(7), eq(TODAY)))
        .thenAnswer(
            call -> {
              assertNull(context.get());
              return chart(7, call.getArgument(0));
            });
    context.set("isolated-fixture");
    try {
      assertEquals(chart(7, 1), service.usage(1, 7));
    } finally {
      context.remove();
    }
    assertEquals(chart(7, 2), service.usage(2, 7));
  }

  @Test
  void sqlTransactionTimeoutCannotBeCachedAsAnEmptyChart() {
    service = new UsageService(db, cache, meters, true, 1, 1, Duration.ofSeconds(2), AT);
    when(db.loadUsage(2, 7, TODAY))
        .thenThrow(new org.springframework.transaction.TransactionTimedOutException("fixture"));
    var failure = assertThrows(PublicFailure.class, () -> service.usage(2, 7));
    assertEquals(503, failure.status);
    assertEquals("STORAGE_UNAVAILABLE", failure.code);
    verify(cache, never()).write(any(), any());
  }

  @Test
  void aFailedCacheReadPerformsOnlyTheSqlLoadAndNoSecondRedisCall() {
    service = new UsageService(db, cache, meters, true, 1, 1, Duration.ofSeconds(2), AT);
    when(cache.read(any(), eq("scope")))
        .thenThrow(new org.springframework.data.redis.RedisConnectionFailureException("fixture"));
    when(db.loadUsage(2, 7, TODAY)).thenReturn(chart(7, 2));
    assertEquals(chart(7, 2), service.usage(2, 7));
    verify(db).loadUsage(2, 7, TODAY);
    verify(cache, never()).write(any(), any());
  }

  @Test
  void invalidWindowsAndUnavailableStorageCannotCreateAnEmptyChart() {
    service = new UsageService(db, cache, meters, true, 1, 1, Duration.ofSeconds(2), AT);
    assertThrows(PublicFailure.class, () -> service.usage(1, 0));
    assertThrows(PublicFailure.class, () -> service.usage(1, 91));
    verifyNoInteractions(db, cache);
    when(db.loadUsage(1, 90, TODAY))
        .thenThrow(new DataAccessResourceFailureException("fixture"))
        .thenReturn(chart(90, 1));
    assertThrows(DataAccessResourceFailureException.class, () -> service.usage(1, 90));
    verify(cache, never()).write(anyString(), any());
    waitFor("pending", 0);
    assertEquals(chart(90, 1), service.usage(1, 90));
    when(db.usageRevision(2)).thenThrow(new DataAccessResourceFailureException("fixture"));
    assertThrows(DataAccessResourceFailureException.class, () -> service.usage(2, 7));
    verify(db, never()).loadUsage(2, 7, TODAY);
  }
}
