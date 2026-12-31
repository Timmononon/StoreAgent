package storeagent.identity;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doAnswer;

import java.time.*;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.amqp.core.*;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Only for a disposable local vhost with no other publisher, consumer or dead letters. */
@SpringBootTest(
    properties = {
      "PLATFORM_EVENTS_ENABLED=true",
      "DEFAULT_TENANT_ID=default",
      "spring.rabbitmq.addresses=127.0.0.1:${SPRING_RABBITMQ_PORT}",
      "spring.rabbitmq.virtual-host=storeagent_projection_test"
    })
@EnabledIfEnvironmentVariable(named = "STOREAGENT_RABBIT_TEST", matches = "isolated")
@EnabledIfEnvironmentVariable(named = "SPRING_RABBITMQ_HOST", matches = "127[.]0[.]0[.]1")
@EnabledIfEnvironmentVariable(named = "SPRING_RABBITMQ_PORT", matches = "[1-9][0-9]{0,4}")
@EnabledIfEnvironmentVariable(
    named = "SPRING_RABBITMQ_VIRTUAL_HOST",
    matches = "storeagent_projection_test")
@EnabledIfEnvironmentVariable(
    named = "IDENTITY_JDBC_URL",
    matches = "jdbc:mysql://127[.]0[.]0[.]1:[0-9]+/storeagent_identity_test(\\?.*)?")
@DirtiesContext
@ExtendWith(OutputCaptureExtension.class)
class RabbitProjectionTest {
  private static final String EXCHANGE = "storeagent.platform.v1";
  @Autowired RabbitTemplate broker;
  @Autowired AmqpAdmin admin;
  @Autowired Sessions sessions;
  @Autowired JdbcTemplate sql;
  @MockitoSpyBean PlatformProjection projection;
  @Autowired UsageService usage;
  private int owner;

  @BeforeEach
  void reserveIsolatedAccount() {
    assertEquals("storeagent_projection_test", broker.getConnectionFactory().getVirtualHost());
    await()
        .atMost(15, TimeUnit.SECONDS)
        .until(
            () -> {
              var main = admin.getQueueInfo(EXCHANGE + ".identity");
              return main != null && main.getConsumerCount() == 1;
            });
    var dead = admin.getQueueInfo(PlatformEventConsumer.DEAD_QUEUE);
    assertEquals(0, dead.getMessageCount());
    assertEquals(0, dead.getConsumerCount());
    var user = sessions.register("broker_" + UUID.randomUUID(), "test password", "user", null);
    owner = user.principal().id();
  }

  @AfterEach
  void removeOnlyTestAccount() {
    if (owner == 0) return;
    sql.update("DELETE FROM account_notifications WHERE account_id=?", owner);
    sql.update("DELETE FROM account_run_usage WHERE account_id=?", owner);
    sql.update("DELETE FROM refresh_sessions WHERE user_id=?", owner);
    sql.update("DELETE FROM accounts WHERE id=?", owner);
  }

  private static String id() {
    return "evt_" + UUID.randomUUID().toString().replace("-", "");
  }

  private static String payload(int owner, String id, String kind, String extra) {
    return """
    {"schema_version":1,"event_id":"%s","type":"%s","tenant_id":"default","account_id":%d,
     "occurred_at":"%s",%s}
    """
        .formatted(
            id,
            kind,
            owner,
            Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS),
            extra);
  }

  private void send(String kind, String json) throws Exception {
    Message request =
        MessageBuilder.withBody(json.getBytes(UTF_8))
            .setContentType(MessageProperties.CONTENT_TYPE_JSON)
            .setDeliveryMode(MessageDeliveryMode.PERSISTENT)
            .setHeader("test-sensitive-header", "private-test-value")
            .build();
    CorrelationData receipt = new CorrelationData();
    broker.send(EXCHANGE, kind, request, receipt);
    assertTrue(receipt.getFuture().get(5, TimeUnit.SECONDS).isAck());
    assertNull(receipt.getReturned());
  }

  private String deadLetter() {
    Message dead = broker.receive(PlatformEventConsumer.DEAD_QUEUE, 10000);
    assertNotNull(dead, "No sanitized message was confirmed on the dead-letter queue");
    assertFalse(dead.getMessageProperties().getHeaders().containsKey("test-sensitive-header"));
    assertFalse(dead.getMessageProperties().getHeaders().containsKey("x-exception-stacktrace"));
    return new String(dead.getBody(), UTF_8);
  }

  @Test
  void duplicateDeliveryDeadLettersAndRepair(CapturedOutput logs) throws Exception {
    String doc =
        payload(
            owner, id(), "document.published", "\"document_id\":\"doc1\",\"version_id\":\"v1\"");
    String run =
        payload(owner, id(), "run.finalized", "\"run_id\":\"run1\",\"status\":\"completed\"");
    // Finish stubbing before the asynchronous listener can call this spy.
    String failingId = id();
    AtomicInteger attempts = new AtomicInteger();
    doAnswer(
            call -> {
              if (attempts.incrementAndGet() <= 3)
                throw new CannotAcquireLockException("test lock");
              return call.callRealMethod();
            })
        .when(projection)
        .project(argThat(event -> event != null && failingId.equals(event.eventId())));
    for (int i = 0; i < 10; i++) {
      send("document.published", doc);
      send("run.finalized", run);
    }
    String failing =
        payload(
            owner, failingId, "document.failed", "\"document_id\":\"doc2\",\"version_id\":\"v2\"");
    send("document.failed", failing);
    String replay = deadLetter();
    assertEquals(3, attempts.get());
    assertEquals(failing, replay);
    assertEquals(1, projection.notifications(owner, 10, null).unread());
    assertEquals(
        1, usage.usage(owner, 7).days().stream().mapToLong(DailyUsage::completed).sum());

    send("document.failed", replay);
    await()
        .atMost(10, TimeUnit.SECONDS)
        .until(() -> projection.notifications(owner, 10, null).unread() == 2);
    assertEquals(4, attempts.get());

    String invalid = run.replace("}", ",\"secret\":\"must-never-enter-dlq\"}");
    send("run.finalized", invalid);
    assertEquals("{\"error\":\"INVALID_PLATFORM_EVENT\"}", deadLetter());
    send("run.finalized", "{\"secret\":\"tiny-test-value\"}");
    assertEquals("{\"error\":\"INVALID_PLATFORM_EVENT\"}", deadLetter());
    send(
        "document.published",
        payload(
            owner, id(), "document.published", "\"document_id\":\"doc3\",\"version_id\":\"v3\""));
    await()
        .atMost(10, TimeUnit.SECONDS)
        .until(() -> projection.notifications(owner, 10, null).unread() == 3);
    assertFalse(logs.getAll().contains("private-test-value"), "AMQP header leaked in error logs");
    assertFalse(logs.getAll().contains("must-never-enter-dlq"), "event body leaked in error logs");
    assertFalse(logs.getAll().contains("tiny-test-value"), "short event leaked in error logs");
    assertEquals(
        1, usage.usage(owner, 7).days().stream().mapToLong(DailyUsage::completed).sum());
  }

  @Test
  void missingDeadQueueCausesRealBrokerRedeliveryInsteadOfLosingAnEvent(CapturedOutput logs)
      throws Exception {
    String event = id();
    AtomicInteger attempts = new AtomicInteger();
    CountDownLatch redelivered = new CountDownLatch(1);
    CountDownLatch restored = new CountDownLatch(1);
    doAnswer(
            call -> {
              if (attempts.incrementAndGet() <= 3)
                throw new CannotAcquireLockException("temporary");
              redelivered.countDown();
              assertTrue(restored.await(10, TimeUnit.SECONDS));
              return call.callRealMethod();
            })
        .when(projection)
        .project(argThat(item -> item != null && event.equals(item.eventId())));
    // Only the test's explicitly isolated, unused and empty dead queue may be removed.
    admin.deleteQueue(PlatformEventConsumer.DEAD_QUEUE, true, true);
    try {
      assertNull(admin.getQueueInfo(PlatformEventConsumer.DEAD_QUEUE));
      send(
          "document.failed",
          payload(
              owner, event, "document.failed", "\"document_id\":\"doc4\",\"version_id\":\"v4\""));
      assertTrue(redelivered.await(10, TimeUnit.SECONDS), "Dead-letter publish was not routed");
    } finally {
      try {
        admin.declareQueue(QueueBuilder.durable(PlatformEventConsumer.DEAD_QUEUE).build());
      } finally {
        restored.countDown();
      }
    }
    await()
        .atMost(10, TimeUnit.SECONDS)
        .until(() -> projection.notifications(owner, 10, null).unread() == 1);
    assertEquals(4, attempts.get());
    assertEquals(0, admin.getQueueInfo(PlatformEventConsumer.DEAD_QUEUE).getMessageCount());
    assertTrue(logs.getAll().contains("PLATFORM_DEAD_LETTER_UNCONFIRMED"));
    assertFalse(logs.getAll().contains("private-test-value"), "AMQP metadata leaked on DLQ outage");
  }

  @Test
  void malformedShortBodyAndMetadataStayOutOfLogsDuringDeadLetterOutage(CapturedOutput logs)
      throws Exception {
    admin.deleteQueue(PlatformEventConsumer.DEAD_QUEUE, true, true);
    try {
      assertNull(admin.getQueueInfo(PlatformEventConsumer.DEAD_QUEUE));
      send("document.failed", "{\"secret\":\"tiny-test-value\"}");
      await()
          .atMost(10, TimeUnit.SECONDS)
          .until(() -> logs.getAll().contains("PLATFORM_DEAD_LETTER_UNCONFIRMED"));
    } finally {
      admin.declareQueue(QueueBuilder.durable(PlatformEventConsumer.DEAD_QUEUE).build());
    }
    assertEquals("{\"error\":\"INVALID_PLATFORM_EVENT\"}", deadLetter());
    assertFalse(logs.getAll().contains("private-test-value"), "AMQP metadata leaked on DLQ outage");
    assertFalse(logs.getAll().contains("tiny-test-value"), "short body leaked on DLQ outage");
  }

  @Test
  void lostConnectionAfterCommitBeforeAckDoesNotDuplicateOrResetAReadNotification()
      throws Exception {
    String event = id();
    AtomicInteger attempts = new AtomicInteger();
    CountDownLatch committed = new CountDownLatch(1);
    CountDownLatch disconnected = new CountDownLatch(1);
    CountDownLatch replayCommitted = new CountDownLatch(1);
    doAnswer(
            call -> {
              if (attempts.incrementAndGet() == 1) {
                TransactionSynchronizationManager.registerSynchronization(
                    new TransactionSynchronization() {
                      @Override
                      public void afterCommit() {
                        committed.countDown();
                        try {
                          assertTrue(disconnected.await(20, TimeUnit.SECONDS));
                        } catch (InterruptedException interrupted) {
                          Thread.currentThread().interrupt();
                          throw new AssertionError(interrupted);
                        }
                      }
                    });
              } else {
                TransactionSynchronizationManager.registerSynchronization(
                    new TransactionSynchronization() {
                      @Override
                      public void afterCommit() {
                        replayCommitted.countDown();
                      }
                    });
              }
              return call.callRealMethod();
            })
        .when(projection)
        .project(argThat(item -> item != null && event.equals(item.eventId())));
    send(
        "document.published",
        payload(
            owner, event, "document.published", "\"document_id\":\"doc5\",\"version_id\":\"v5\""));
    NotificationRead marked;
    try {
      assertTrue(committed.await(10, TimeUnit.SECONDS));
      marked = projection.markRead(owner, event);
      var connection = (CachingConnectionFactory) broker.getConnectionFactory();
      connection.resetConnection();
    } finally {
      disconnected.countDown();
    }
    assertTrue(replayCommitted.await(25, TimeUnit.SECONDS));
    assertEquals(2, attempts.get());
    var page = projection.notifications(owner, 10, null);
    assertEquals(1, page.items().size());
    assertEquals(marked.read_at(), page.items().getFirst().read_at());
    assertEquals(0, page.unread());
  }
}
