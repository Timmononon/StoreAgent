package storeagent.identity;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.*;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.ImmediateRequeueAmqpException;
import org.springframework.amqp.core.*;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.listener.AbstractMessageListenerContainer;
import org.springframework.amqp.rabbit.listener.MessageListenerContainer;
import org.springframework.amqp.support.AmqpHeaders;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.stream.annotation.StreamRetryTemplate;
import org.springframework.cloud.stream.config.ConsumerEndpointCustomizer;
import org.springframework.cloud.stream.config.ListenerContainerCustomizer;
import org.springframework.context.annotation.*;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.integration.amqp.inbound.AmqpInboundChannelAdapter;
import org.springframework.messaging.support.ErrorMessage;
import org.springframework.retry.support.RetryTemplate;

@Configuration(proxyBeanMethods = false)
@Conditional(PlatformEventConsumer.Enabled.class)
@PropertySource("classpath:platform-events.properties")
class PlatformEventConsumer {
  static final String DEAD_QUEUE = "storeagent.platform.v1.identity.dlq";
  private static final byte[] INVALID =
      "{\"error\":\"INVALID_PLATFORM_EVENT\"}".getBytes(StandardCharsets.UTF_8);

  // Use the same Boolean conversion as the read API, including the 1/0 environment forms.
  static final class Enabled implements Condition {
    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
      return context.getEnvironment().getProperty("PLATFORM_EVENTS_ENABLED", Boolean.class, false);
    }
  }

  @Bean
  Queue platformDeadQueue() {
    return QueueBuilder.durable(DEAD_QUEUE).build();
  }

  @Bean
  ListenerContainerCustomizer<MessageListenerContainer> platformEnvelope() {
    // A failed dead-letter handler can log amqp_raw_message, bypassing mapped header filters.
    // Accept only a plain JSON byte body and broker delivery metadata from the original envelope.
    return (container, destination, group) -> {
      if (!"identity".equals(group)) return;
      ((AbstractMessageListenerContainer) container)
          .setAfterReceivePostProcessors(
              raw -> {
                var delivered = raw.getMessageProperties();
                var safe = new MessageProperties();
                safe.setDeliveryTag(delivered.getDeliveryTag());
                safe.setReceivedRoutingKey(delivered.getReceivedRoutingKey());
                safe.setRedelivered(delivered.getRedelivered());
                return new Message(raw.getBody(), safe);
              });
    };
  }

  @Bean
  ConsumerEndpointCustomizer<AmqpInboundChannelAdapter> platformInput() {
    // Header filtering alone leaves the raw AMQP message in the error channel's sourceData.
    return (adapter, destination, group) -> {
      if ("identity".equals(group)) adapter.setBindSourceMessage(false);
    };
  }

  @Bean
  @StreamRetryTemplate
  RetryTemplate platformRetry(
      @Value("${spring.cloud.stream.bindings.platformEvents-in-0.consumer.max-attempts}")
          int attempts) {
    return RetryTemplate.builder()
        .maxAttempts(attempts)
        .exponentialBackoff(200, 2, 1000)
        .retryOn(DeliveryFailure.class)
        .traversingCauses()
        .build();
  }

  @Bean
  Consumer<org.springframework.messaging.Message<byte[]>> platformEvents(
      PlatformProjection projection) {
    return message -> {
      byte[] body = message.getPayload();
      var routingKey = message.getHeaders().get(AmqpHeaders.RECEIVED_ROUTING_KEY, String.class);
      PlatformEvent event = PlatformEvent.decode(body, routingKey, projection.tenant());
      try {
        projection.project(event);
      } catch (RuntimeException failed) {
        // Only a validated business event may be replayed. The binder owns all retry attempts.
        throw new DeliveryFailure(body);
      }
    };
  }

  @Bean
  Consumer<ErrorMessage> platformDeadLetter(RabbitTemplate rabbit) {
    return error -> {
      byte[] body = INVALID;
      for (Throwable t = error.getPayload(); t != null; t = t.getCause()) {
        if (t instanceof DeliveryFailure failed) {
          body = failed.validated;
          break;
        }
      }
      var message =
          MessageBuilder.withBody(body)
              .setContentType(MessageProperties.CONTENT_TYPE_JSON)
              .setDeliveryMode(MessageDeliveryMode.PERSISTENT)
              .build();
      var receipt = new CorrelationData();
      try {
        rabbit.send("", DEAD_QUEUE, message, receipt);
        if (receipt.getFuture().get(3, TimeUnit.SECONDS).isAck() && receipt.getReturned() == null)
          return;
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
      } catch (AmqpException | ExecutionException | TimeoutException unavailable) {
        // The original delivery is still unacknowledged.
      }
      // NO_ROUTE can return immediately. Bound redelivery pressure until the DLQ is repaired.
      LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(500));
      throw new ImmediateRequeueAmqpException("PLATFORM_DEAD_LETTER_UNCONFIRMED");
    };
  }

  private static final class DeliveryFailure extends RuntimeException {
    private final byte[] validated;

    DeliveryFailure(byte[] validated) {
      super("PLATFORM_PROJECTION_FAILED");
      this.validated = validated;
    }
  }
}
