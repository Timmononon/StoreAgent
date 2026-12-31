package storeagent.identity;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.*;

class IdentitySecurityTest {
  @Test
  void emptyMetricsKeyDisablesScrapingAndInternalCapabilitiesAreNotInterchangeable()
      throws Exception {
    var json = new ObjectMapper();
    String directory = "d".repeat(40);
    assertThrows(
        IllegalStateException.class,
        () -> new EdgeGuard(null, null, json, 18120, directory, directory, Set.of()));
    var guard = new EdgeGuard(null, null, json, 18120, directory, "", Set.of());
    for (int port : List.of(18120, 8000)) {
      var request = new MockHttpServletRequest("GET", "/internal/metrics/prometheus");
      request.setLocalPort(port);
      request.addHeader("Authorization", "Bearer ");
      request.addHeader("X-Directory-Key", directory);
      var response = new MockHttpServletResponse();
      guard.doFilter(request, response, (req, res) -> fail("metrics should be disabled"));
      assertEquals(404, response.getStatus());
    }
  }

  @Test
  void publicSpecCombinesEngineAndAccountContractsWithoutInternalEndpoints() throws Exception {
    var json = new ObjectMapper();
    var out = new ByteArrayOutputStream();
    var engine = json.createObjectNode();
    engine.putObject("paths").putObject("/v1/threads");
    engine.putObject("components").putObject("schemas").putObject("Thread");
    new PublicApiSpec(json).write(new ByteArrayInputStream(json.writeValueAsBytes(engine)), out);
    var combined = json.readTree(out.toByteArray());
    var paths = combined.required("paths");
    assertTrue(paths.has("/v1/threads"));
    assertTrue(combined.at("/components/schemas/Thread").isObject());
    for (String path :
        List.of(
            "/v1/admin/users/audit-events",
            "/v1/admin/users/{id}/limits",
            "/v1/me/notifications",
            "/v1/me/notifications/{id}/read",
            "/v1/me/usage",
            "/v1/admin/operations/overview")) {
      for (var method : paths.required(path)) {
        assertTrue(method.at("/security/0/HTTPBearer").isArray());
        String ref = method.at("/responses/200/content/application~1json/schema/$ref").asText();
        assertTrue(ref.startsWith("#/components/schemas/"));
        assertTrue(combined.at(ref.substring(1)).isObject());
      }
    }
    paths.fieldNames().forEachRemaining(name -> assertFalse(name.startsWith("/internal/")));
  }

  @Test
  void readsPythonPasswordVectors() {
    var passwords = new Passwords(100000);
    for (String encoded :
        new String[] {
          "pbkdf2_sha256$100000$YWJjMTIzLXN5bnRoZXRpYw==$FJSZlTqArtKwhCV3ovD+fLB6xSmRqt//6Qo/DhVGhu4=",
          "$2b$04$abcdefghijklmnopqrstuuU48QuRXDaQUg1dUWefjM34/AYmb40FG",
          "$bcrypt-sha256$v=2,t=2b,r=4$abcdefghijklmnopqrstuu$MDT68m2SoZt94iaDHa/FheZoD1IJQpa"
        }) {
      assertTrue(passwords.matches("迁移-fixture", encoded));
      assertFalse(passwords.matches("wrong", encoded));
    }
    assertFalse(passwords.matches("x", "pbkdf2_sha256$bad"));
    assertTrue(passwords.matches("新密码", passwords.hash("新密码")));
  }

  @Test
  void authenticatesOnlyItsOwnAudienceAndRetainsImmutableId() {
    var tokens = new Tokens("w".repeat(48), "e".repeat(48), 15);
    var actor = new Principal(41, "原账号", "admin", 3);
    assertEquals(actor, tokens.parseAccess(tokens.access(actor)));
    assertThrows(PublicFailure.class, () -> tokens.parseAccess(tokens.internal(actor)));
    assertThrows(PublicFailure.class, () -> tokens.parseAccess(tokens.freshRefresh()));
    assertNotEquals(tokens.freshRefresh(), tokens.freshRefresh());
  }

  @Test
  void credentialsStayOutOfStringRepresentations() {
    assertFalse(
        new Grant("access_secret", "refresh_secret", new Principal(3, "a", "user", 0))
            .toString()
            .contains("secret"));
    assertFalse(new Credentials("a", "secret", "admin", "secret").toString().contains("secret"));
  }

  @Test
  void errorResponsesCarryBrowserProtocolHeaders() {
    var errors = new PublicErrors();
    assertEquals("19", errors.handle(new Throttled(19)).getHeaders().getFirst("Retry-After"));
    assertEquals(
        "Bearer",
        errors.handle(PublicFailure.unauthorized()).getHeaders().getFirst("WWW-Authenticate"));
  }
}
