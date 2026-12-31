package storeagent.identity;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.time.format.DateTimeParseException;
import java.util.Set;
import java.util.regex.Pattern;

/** The broker carries only the allowlisted terminal facts in platform_event_v1.json. */
record PlatformEvent(
    String eventId,
    String type,
    String tenantId,
    int accountId,
    Instant occurredAt,
    String documentId,
    String versionId,
    String runId,
    String status) {
  private static final ObjectMapper JSON =
      new ObjectMapper()
          .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
  static final Pattern TENANT = Pattern.compile("[a-z][a-z0-9_.:-]{0,63}");
  static final Pattern EVENT_ID = Pattern.compile("evt_[0-9a-f]{32}");
  private static final Pattern ID = Pattern.compile("[A-Za-z0-9_.:-]{1,64}");
  private static final Pattern UTC =
      Pattern.compile(
          "[1-9][0-9]{3}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(?:\\.[0-9]{1,6})?Z");
  private static final Set<String> STATUSES = Set.of("completed", "failed", "cancelled");

  static PlatformEvent decode(byte[] payload, String routingKey, String tenant) {
    if (payload == null || payload.length > 2048) throw new InvalidPlatformEvent();
    try {
      var node = JSON.readTree(new String(payload, StandardCharsets.UTF_8));
      if (node == null
          || !node.isObject()
          || node.size() != 8
          || !node.path("schema_version").isInt()
          || node.path("schema_version").intValue() != 1
          || !node.path("account_id").isInt()
          || node.path("account_id").intValue() <= 0
          || !tenant.equals(node.path("tenant_id").textValue())
          || !TENANT.matcher(tenant).matches()) {
        throw new InvalidPlatformEvent();
      }
      String type = node.path("type").textValue();
      if (type == null || !type.equals(routingKey)) throw new InvalidPlatformEvent();
      String id = field(node, "event_id", EVENT_ID);
      int account = node.get("account_id").intValue();
      String timestamp = field(node, "occurred_at", UTC);
      Instant at =
          LocalDateTime.parse(timestamp.substring(0, timestamp.length() - 1))
              .toInstant(ZoneOffset.UTC);
      return switch (type) {
        case "document.published", "document.failed" ->
            new PlatformEvent(
                id,
                type,
                tenant,
                account,
                at,
                field(node, "document_id", ID),
                field(node, "version_id", ID),
                null,
                null);
        case "run.finalized" -> {
          String status = field(node, "status", ID);
          if (!STATUSES.contains(status)) throw new InvalidPlatformEvent();
          yield new PlatformEvent(
              id, type, tenant, account, at, null, null, field(node, "run_id", ID), status);
        }
        default -> throw new InvalidPlatformEvent();
      };
    } catch (IOException | DateTimeParseException ignored) {
      // Do not include a parser exception, raw JSON fragment or AMQP headers in diagnostics.
      throw new InvalidPlatformEvent();
    }
  }

  private static String field(JsonNode data, String key, Pattern pattern) {
    String value = data.path(key).textValue();
    if (value == null || !pattern.matcher(value).matches()) throw new InvalidPlatformEvent();
    return value;
  }
}

final class InvalidPlatformEvent extends RuntimeException {
  InvalidPlatformEvent() {
    super("INVALID_PLATFORM_EVENT");
  }
}
