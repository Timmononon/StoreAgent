package storeagent.identity;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.security.*;
import java.util.*;
import java.util.regex.*;
import javax.crypto.*;
import javax.crypto.spec.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.crypto.bcrypt.BCrypt;
import org.springframework.stereotype.Component;

@Component
class Passwords {
  private final int rounds;
  private final SecureRandom random = new SecureRandom();
  private static final Pattern LEGACY =
      Pattern.compile(
          "^\\$bcrypt-sha256\\$(?:(2[ab]),(\\d{1,2})|v=2,t=(2b),r=(\\d{1,2}))\\$([./A-Za-z0-9]{22})\\$([./A-Za-z0-9]{31})$");

  Passwords(@Value("${PASSWORD_PBKDF2_ROUNDS:310000}") int rounds) {
    if (rounds < 100000 || rounds > 5000000)
      throw new IllegalArgumentException("PBKDF2 rounds out of range");
    this.rounds = rounds;
  }

  String hash(String password) {
    byte[] salt = new byte[16];
    random.nextBytes(salt);
    return "pbkdf2_sha256$"
        + rounds
        + "$"
        + Base64.getEncoder().encodeToString(salt)
        + "$"
        + Base64.getEncoder().encodeToString(derive(password, salt, rounds));
  }

  private static byte[] derive(String password, byte[] salt, int rounds) {
    var spec = new PBEKeySpec(password.toCharArray(), salt, rounds, 256);
    try {
      return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
    } catch (GeneralSecurityException ex) {
      throw new IllegalStateException(ex);
    } finally {
      spec.clearPassword();
    }
  }

  boolean matches(String password, String stored) {
    if (password == null || stored == null || password.isEmpty()) return false;
    if (stored.startsWith("pbkdf2_sha256$")) {
      String[] p = stored.split("\\$", -1);
      if (p.length != 4) return false;
      try {
        int count = Integer.parseInt(p[1]);
        if (count < 1 || count > 5000000) return false;
        return MessageDigest.isEqual(
            Base64.getDecoder().decode(p[3]),
            derive(password, Base64.getDecoder().decode(p[2]), count));
      } catch (IllegalArgumentException bad) {
        return false;
      }
    }
    try {
      if (stored.startsWith("$2")) {
        byte[] raw = password.getBytes(UTF_8);
        return BCrypt.checkpw(Arrays.copyOf(raw, Math.min(raw.length, 72)), stored);
      }
      var m = LEGACY.matcher(stored);
      if (!m.matches()) return false;
      boolean v1 = m.group(1) != null;
      String cost = String.format(Locale.ROOT, "%02d", Integer.parseInt(m.group(v1 ? 2 : 4)));
      byte[] input = password.getBytes(UTF_8), digest;
      if (v1) digest = MessageDigest.getInstance("SHA-256").digest(input);
      else {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(m.group(5).getBytes(UTF_8), "HmacSHA256"));
        digest = mac.doFinal(input);
      }
      return BCrypt.checkpw(
          Base64.getEncoder().encodeToString(digest),
          "$" + m.group(v1 ? 1 : 3) + "$" + cost + "$" + m.group(5) + m.group(6));
    } catch (IllegalArgumentException | GeneralSecurityException bad) {
      return false;
    }
  }
}
