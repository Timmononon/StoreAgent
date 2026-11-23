package storeagent.identity;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class IdentitySecurityTest {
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
