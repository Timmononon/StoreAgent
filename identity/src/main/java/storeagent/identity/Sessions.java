package storeagent.identity;

import java.text.Normalizer;
import java.time.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

record Grant(String access, String refresh, Principal principal) {
  @Override
  public String toString() {
    return "Grant[redacted]";
  }
}

record SessionRow(LocalDateTime expires, LocalDateTime revoked) {}

@Service
class Sessions {
  final Accounts accounts;
  final JdbcTemplate sql;
  private final Passwords passwords;
  private final Tokens tokens;
  private final String invite;
  private final int days, retention;
  private final String dummy;

  Sessions(
      Accounts accounts,
      JdbcTemplate sql,
      Passwords passwords,
      Tokens tokens,
      @Value("${ADMIN_INVITE_CODE:}") String invite,
      @Value("${JWT_REFRESH_EXPIRE_DAYS:7}") int days,
      @Value("${AUTH_REFRESH_LEDGER_RETENTION_DAYS:30}") int retention) {
    this.accounts = accounts;
    this.sql = sql;
    this.passwords = passwords;
    this.tokens = tokens;
    this.invite = invite;
    this.days = days;
    this.retention = retention;
    dummy = passwords.hash(UUID.randomUUID().toString());
  }

  static LocalDateTime now() {
    return LocalDateTime.now(Clock.systemUTC());
  }

  static String name(String value) {
    if (value == null) throw PublicFailure.invalid("请输入用户名");
    String name = Normalizer.normalize(value, Normalizer.Form.NFKC).strip();
    if (name.isEmpty()
        || name.codePointCount(0, name.length()) > 100
        || name.chars().anyMatch(Character::isISOControl)) throw PublicFailure.invalid("用户名无效");
    return name;
  }

  static void checkPassword(String value) {
    if (value == null || value.isBlank() || value.codePointCount(0, value.length()) > 1024)
      throw PublicFailure.invalid("密码无效");
  }

  @Transactional
  public Grant register(String name, String password, String role, String adminCode) {
    checkPassword(password);
    if (role == null || role.isBlank()) role = "user";
    if (!Set.of("admin", "user").contains(role)) throw PublicFailure.invalid("角色无效");
    if (role.equals("admin") && (invite.isBlank() || !Tokens.equal(invite, adminCode)))
      throw PublicFailure.forbidden();
    try {
      return issue(accounts.saveAndFlush(new Account(name, passwords.hash(password), role)));
    } catch (DataIntegrityViolationException duplicate) {
      throw new PublicFailure(409, "CONFLICT", "用户名已存在");
    }
  }

  @Transactional
  public Grant login(String name, String password) {
    checkPassword(password);
    Account a = accounts.lockName(name).orElse(null);
    boolean valid = passwords.matches(password, a == null ? dummy : a.passwordHash);
    if (!valid || a == null || !a.enabled) throw PublicFailure.unauthorized();
    if (!a.passwordHash.startsWith("pbkdf2_sha256$")) a.passwordHash = passwords.hash(password);
    return issue(a);
  }

  private Grant issue(Account a) {
    String raw = tokens.freshRefresh();
    LocalDateTime now = now();
    sql.update(
        "INSERT INTO refresh_sessions(token_hash,user_id,created_at,expires_at) VALUES (?,?,?,?)",
        Tokens.digest(raw),
        a.id,
        now,
        now.plusDays(days));
    Principal p = Principal.of(a);
    return new Grant(tokens.access(p), raw, p);
  }

  private static boolean validRefresh(String raw) {
    return raw != null && raw.matches("[A-Za-z0-9_-]{64,256}");
  }

  private Account lockOwner(String hash) {
    List<Integer> user =
        sql.queryForList(
            "SELECT user_id FROM refresh_sessions WHERE token_hash=?", Integer.class, hash);
    return user.isEmpty() ? null : accounts.lockId(user.getFirst()).orElse(null);
  }

  @Transactional
  public Optional<Grant> rotate(String raw) {
    if (!validRefresh(raw)) return Optional.empty();
    String hash = Tokens.digest(raw);
    Account a = lockOwner(hash);
    if (a == null || !a.enabled) return Optional.empty();
    List<SessionRow> rows =
        sql.query(
            "SELECT expires_at,revoked_at FROM refresh_sessions WHERE token_hash=? AND user_id=?"
                + " FOR UPDATE",
            (rs, i) ->
                new SessionRow(
                    rs.getObject(1, LocalDateTime.class), rs.getObject(2, LocalDateTime.class)),
            hash,
            a.id);
    if (rows.isEmpty() || !rows.getFirst().expires().isAfter(now())) return Optional.empty();
    if (rows.getFirst().revoked() != null) {
      revoke(a.id);
      return Optional.empty();
    }
    sql.update("UPDATE refresh_sessions SET revoked_at=? WHERE token_hash=?", now(), hash);
    return Optional.of(issue(a));
  }

  @Transactional
  public int logout(String raw) {
    if (!validRefresh(raw)) return 0;
    String hash = Tokens.digest(raw);
    if (lockOwner(hash) == null) return 0;
    return sql.update(
        "UPDATE refresh_sessions SET revoked_at=? WHERE token_hash=? AND revoked_at IS NULL AND"
            + " expires_at>?",
        now(),
        hash,
        now());
  }

  @Transactional
  public int logoutAll(int id) {
    accounts.lockId(id).orElseThrow(PublicFailure::unauthorized);
    return revoke(id);
  }

  int revoke(int id) {
    return sql.update(
        "UPDATE refresh_sessions SET revoked_at=? WHERE user_id=? AND revoked_at IS NULL AND"
            + " expires_at>?",
        now(),
        id,
        now());
  }

  Principal authenticate(String raw) {
    Principal claimed = tokens.parseAccess(raw);
    // Every access still observes MySQL. Do not fetch password hashes or hydrate managed entities.
    Principal current =
        sql.query(
            "SELECT id, username, role, credential_version FROM accounts WHERE id=? AND"
                + " enabled=TRUE",
            rs ->
                rs.next()
                    ? new Principal(rs.getInt(1), rs.getString(2), rs.getString(3), rs.getLong(4))
                    : null,
            claimed.id());
    if (current == null
        || current.version() != claimed.version()
        || !current.username().equals(claimed.username())) throw PublicFailure.unauthorized();
    return current;
  }

  @Scheduled(cron = "0 15 3 * * *", zone = "UTC")
  public void cleanup() {
    LocalDateTime before = now().minusDays(retention);
    for (int batch = 0; batch < 100; batch++) {
      if (sql.update(
              "DELETE FROM refresh_sessions WHERE expires_at < ? ORDER BY expires_at LIMIT 1000",
              before)
          < 1000) break;
    }
  }
}
