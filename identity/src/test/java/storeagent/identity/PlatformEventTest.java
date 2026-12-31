package storeagent.identity;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.ImmediateRequeueAmqpException;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.messaging.support.ErrorMessage;

class PlatformEventTest {
  private static final String RUN =
      """
      {"schema_version":1,"event_id":"evt_00112233445566778899aabbccddeeff",
       "type":"run.finalized","tenant_id":"default","account_id":3,
       "occurred_at":"2026-12-31T15:59:59.999999Z","run_id":"run_1","status":"completed"}
      """;

  private PlatformEvent decode(String text) {
    return PlatformEvent.decode(text.getBytes(UTF_8), "run.finalized", "default");
  }

  @Test
  void acceptsOnlyStrictVersionedEventsOnTheirOwnRoute() {
    var event = decode(RUN);
    assertEquals(3, event.accountId());
    assertEquals(Instant.parse("2026-12-31T15:59:59.999999Z"), event.occurredAt());
    for (String invalid :
        List.of(
            RUN.replace("\"schema_version\":1", "\"schema_version\":2"),
            RUN.replace("\"schema_version\":1", "\"schema_version\":true"),
            RUN.replace("\"account_id\":3", "\"account_id\":\"3\""),
            RUN.replace("\"account_id\":3", "\"account_id\":3.5"),
            RUN.replace("\"account_id\":3", "\"account_id\":2147483648"),
            RUN.replace("\"account_id\":3", "\"account_id\":0"),
            RUN.replace("default", "other"),
            RUN.replace("completed", "running"),
            RUN.replace("run_1", "/etc/passwd"),
            RUN.replace("2026-12-31", "2026-02-30"),
            RUN.replace("Z\"", "+00:00\""),
            RUN.replace("}", ",\"token\":\"test-sensitive\"}"),
            RUN.replace("}", ",\"status\":\"failed\"}"),
            RUN + "{}",
            RUN + " ".repeat(2048))) {
      var error = assertThrows(InvalidPlatformEvent.class, () -> decode(invalid));
      assertNull(error.getCause());
      assertEquals("INVALID_PLATFORM_EVENT", error.getMessage());
    }
    assertThrows(
        InvalidPlatformEvent.class,
        () -> PlatformEvent.decode(RUN.getBytes(UTF_8), "document.failed", "default"));
  }

  @Test
  void unconfirmedDeadLetterNeverAcknowledgesOriginal() {
    RabbitTemplate broker = mock(RabbitTemplate.class);
    doAnswer(
            call -> {
              CorrelationData receipt = call.getArgument(3);
              receipt.getFuture().complete(new CorrelationData.Confirm(false, "nack"));
              return null;
            })
        .when(broker)
        .send(
            eq(""),
            eq(PlatformEventConsumer.DEAD_QUEUE),
            any(org.springframework.amqp.core.Message.class),
            any(CorrelationData.class));
    var failed = new ErrorMessage(new InvalidPlatformEvent());
    var deliver = new PlatformEventConsumer().platformDeadLetter(broker);
    assertThrows(ImmediateRequeueAmqpException.class, () -> deliver.accept(failed));
  }
}
