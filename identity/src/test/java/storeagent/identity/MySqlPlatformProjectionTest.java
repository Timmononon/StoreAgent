package storeagent.identity;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.time.*;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cloud.stream.binding.BindingService;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest(
    properties = {
      "PLATFORM_EVENTS_ENABLED=false",
      "DEFAULT_TENANT_ID=default",
      "ADMIN_INVITE_CODE=fixture-invite"
    })
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(
    named = "IDENTITY_JDBC_URL",
    matches = "jdbc:mysql://127[.]0[.]0[.]1:[0-9]+/storeagent_identity_test(\\?.*)?")
@Transactional
class MySqlPlatformProjectionTest {
  @Autowired PlatformProjection projection;
  @Autowired UsageService usageService;
  @Autowired Sessions sessions;
  @Autowired JdbcTemplate sql;
  @Autowired MockMvc http;
  @Autowired ApplicationContext application;
  @MockitoBean AbuseLimits limits;
  @MockitoSpyBean OperationsService probes;

  private Grant account() {
    return sessions.register("fixture_" + UUID.randomUUID(), "test password", "user", null);
  }

  private static String id() {
    return "evt_" + UUID.randomUUID().toString().replace("-", "");
  }

  @Test
  void operationsRequiresCurrentAdministratorBeforeProbing() throws Exception {
    String path = "/v1/admin/operations/overview";
    var user = account();
    http.perform(get(path)).andExpect(status().isUnauthorized());
    http.perform(get(path).header("Authorization", "Bearer " + user.access()))
        .andExpect(status().isForbidden());
    verify(probes, never()).collect();
    var admin =
        sessions.register(
            "fixture_" + UUID.randomUUID(), "test password", "admin", "fixture-invite");
    var state = new ServiceView("engine", "unknown", null, "暂不可用");
    doReturn(new HealthSnapshot(Instant.now(), null, List.of(state))).when(probes).collect();
    http.perform(get(path).header("Authorization", "Bearer " + admin.access()))
        .andExpect(status().isOk())
        .andExpect(
            header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")))
        .andExpect(jsonPath("$.services[0].status").value("unknown"))
        .andExpect(jsonPath("$.capacities.length()").value(3));
    verify(probes).collect();
  }

  @Test
  void disabledConsumerStillServesOnlyTheCallersNotifications() throws Exception {
    assertFalse(application.containsBean("platformEvents"));
    assertFalse(application.containsBean("platformDeadQueue"));
    assertTrue(
        application
            .getBean(BindingService.class)
            .getConsumerBindings("platformEvents-in-0")
            .isEmpty());
    var a = account();
    var b = account();
    int owner = a.principal().id();
    var at = Instant.parse("2026-12-31T16:00:00Z");
    var first =
        new PlatformEvent(
            id(), "document.published", "default", owner, at, "doc_A", "v1", null, null);
    var second =
        new PlatformEvent(id(), "document.failed", "default", owner, at, "doc_A", "v2", null, null);
    for (int i = 0; i < 10; i++) projection.project(first);
    projection.project(second);
    var otherTenant = new PlatformProjection(sql, "elsewhere", true);
    otherTenant.project(
        new PlatformEvent(
            id(), "document.failed", "elsewhere", owner, at, "doc_X", "v2", null, null));
    assertEquals(1, otherTenant.notifications(owner, 3, null).unread());

    String inbox = "/v1/me/notifications";
    String mark = inbox + "/" + first.eventId() + "/read";
    http.perform(get(inbox)).andExpect(status().isUnauthorized());
    http.perform(get(inbox).param("size", "1").header("Authorization", "Bearer " + a.access()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.enabled").value(false))
        .andExpect(jsonPath("$.unread").value(2))
        .andExpect(jsonPath("$.items.length()").value(1))
        .andExpect(jsonPath("$.items[0].id").value(second.eventId()))
        .andExpect(jsonPath("$.items[0].occurred_at").value("2026-12-31T16:00:00Z"))
        .andExpect(jsonPath("$.next_cursor").value(second.eventId()));
    http.perform(
            get(inbox)
                .param("cursor", second.eventId())
                .header("Authorization", "Bearer " + a.access()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items.length()").value(1))
        .andExpect(jsonPath("$.items[0].id").value(first.eventId()))
        .andExpect(jsonPath("$.next_cursor").isEmpty());
    http.perform(
            get(inbox)
                .param("account_id", "" + owner)
                .header("Authorization", "Bearer " + b.access()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.unread").value(0));
    http.perform(
            get(inbox)
                .param("cursor", second.eventId())
                .header("Authorization", "Bearer " + b.access()))
        .andExpect(status().isBadRequest());
    http.perform(get(inbox).param("size", "101").header("Authorization", "Bearer " + a.access()))
        .andExpect(status().isBadRequest());
    http.perform(
            post(mark)
                .contentType("application/json")
                .content("{}")
                .header("Authorization", "Bearer " + b.access()))
        .andExpect(status().isNotFound());
    http.perform(
            post(mark)
                .contentType("application/json")
                .content("{\"account_id\":1}")
                .header("Authorization", "Bearer " + a.access()))
        .andExpect(status().isBadRequest());
    http.perform(
            post(mark)
                .contentType("application/json")
                .content("{}")
                .header("Authorization", "Bearer " + a.access()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.id").value(first.eventId()))
        .andExpect(jsonPath("$.read_at").isString());
    var read = projection.markRead(owner, first.eventId());
    projection.project(first);
    assertEquals(1, projection.notifications(owner, 10, null).unread());
    assertEquals(read, projection.markRead(owner, first.eventId()));
  }

  @Test
  void countUniqueRunsByBeijingEndDateWithoutCountingRequestsOrRedeliveries() throws Exception {
    var a = account();
    var b = account();
    int owner = a.principal().id();
    var day = LocalDate.now(ZoneId.of("Asia/Shanghai")).minusDays(1);
    var midnight = day.atStartOfDay(ZoneId.of("Asia/Shanghai")).toInstant();
    var before = midnight.minusNanos(1000);
    for (int i = 0; i < 10; i++)
      projection.project(
          new PlatformEvent(
              id(), "run.finalized", "default", owner, before, null, null, "r1", "completed"));
    projection.project(
        new PlatformEvent(
            id(), "run.finalized", "default", owner, midnight, null, null, "r2", "failed"));
    projection.project(
        new PlatformEvent(
            id(), "run.finalized", "default", owner, midnight, null, null, "r3", "cancelled"));
    var usage = usageService.usage(owner, 7);
    assertEquals(day.minusDays(1), usage.started_on());
    assertNotNull(usage.updated_at());
    assertTrue(usage.days().contains(new DailyUsage(day, 0, 1, 1)));
    assertTrue(usage.days().contains(new DailyUsage(day.minusDays(1), 1, 0, 0)));
    var other = new PlatformProjection(sql, "elsewhere", true);
    other.project(
        new PlatformEvent(
            id(), "run.finalized", "elsewhere", owner, midnight, null, null, "r2", "completed"));
    assertEquals(usage, usageService.usage(owner, 7));

    http.perform(
            get("/v1/me/usage").param("days", "0").header("Authorization", "Bearer " + a.access()))
        .andExpect(status().isBadRequest());
    http.perform(
            get("/v1/me/usage").param("days", "91").header("Authorization", "Bearer " + a.access()))
        .andExpect(status().isBadRequest());
    http.perform(get("/v1/me/usage").header("Authorization", "Bearer " + a.access()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.days.length()").value(7))
        .andExpect(jsonPath("$.started_on").value(day.minusDays(1).toString()));
    http.perform(get("/v1/me/usage").header("Authorization", "Bearer " + b.access()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.started_on").isEmpty())
        .andExpect(jsonPath("$.updated_at").isEmpty());
  }
}
