package storeagent.identity;

import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.*;
import com.nimbusds.jwt.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.Instant;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

record Principal(int id, String username, String role, long version) {
  static Principal of(Account a) {
    return new Principal(a.id, a.username, a.role, a.version);
  }
}

@Component
class Tokens {
  private final byte[] web, engine;
  private final int minutes;
  private final SecureRandom random = new SecureRandom();

  Tokens(
      @Value("${ACCESS_SIGNING_KEY}") String web,
      @Value("${ENGINE_SIGNING_KEY}") String engine,
      @Value("${JWT_EXPIRE_MINUTES:30}") int minutes) {
    this.web = web.getBytes(StandardCharsets.UTF_8);
    this.engine = engine.getBytes(StandardCharsets.UTF_8);
    if (this.web.length < 32 || this.engine.length < 32 || web.equals(engine) || minutes < 1)
      throw new IllegalStateException("Invalid token configuration");
    this.minutes = minutes;
  }

  String access(Principal a) {
    return sign(a, "storeagent-web", web, minutes * 60, LimitPolicy.DEFAULT);
  }

  String internal(Principal a) {
    return internal(a, LimitPolicy.DEFAULT);
  }

  String internal(Principal a, LimitPolicy policy) {
    return sign(a, "storeagent-engine", engine, 30, policy);
  }

  private String sign(Principal a, String audience, byte[] key, int seconds, LimitPolicy policy) {
    Instant now = Instant.now();
    var claims =
        new JWTClaimsSet.Builder()
            .issuer("storeagent-identity")
            .audience(audience)
            .subject(a.username())
            .claim("uid", a.id())
            .claim("role", a.role())
            .claim("ver", a.version())
            .issueTime(Date.from(now))
            .expirationTime(Date.from(now.plusSeconds(seconds)))
            .jwtID(UUID.randomUUID().toString());
    if (policy.run_requests_per_minute() != null)
      claims.claim("run_requests_per_minute", policy.run_requests_per_minute());
    if (policy.uploads_per_hour() != null)
      claims.claim("uploads_per_hour", policy.uploads_per_hour());
    try {
      var t = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims.build());
      t.sign(new MACSigner(key));
      return t.serialize();
    } catch (JOSEException ex) {
      throw new IllegalStateException(ex);
    }
  }

  Principal parseAccess(String raw) {
    try {
      SignedJWT t = SignedJWT.parse(raw);
      if (!JWSAlgorithm.HS256.equals(t.getHeader().getAlgorithm())
          || !t.verify(new MACVerifier(web))) throw PublicFailure.unauthorized();
      var c = t.getJWTClaimsSet();
      Instant now = Instant.now();
      if (!"storeagent-identity".equals(c.getIssuer())
          || !List.of("storeagent-web").equals(c.getAudience())
          || !c.getExpirationTime().toInstant().isAfter(now)
          || c.getIssueTime().toInstant().isAfter(now.plusSeconds(5))
          || c.getJWTID() == null
          || c.getSubject() == null) throw PublicFailure.unauthorized();
      return new Principal(
          c.getIntegerClaim("uid"),
          c.getSubject(),
          c.getStringClaim("role"),
          c.getLongClaim("ver"));
    } catch (Exception bad) {
      throw PublicFailure.unauthorized();
    }
  }

  String freshRefresh() {
    byte[] raw = new byte[48];
    random.nextBytes(raw);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
  }

  static String digest(String raw) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException ex) {
      throw new IllegalStateException(ex);
    }
  }

  static boolean equal(String a, String b) {
    return a != null
        && b != null
        && MessageDigest.isEqual(
            a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
  }
}
