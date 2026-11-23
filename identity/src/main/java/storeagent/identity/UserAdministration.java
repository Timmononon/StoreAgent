package storeagent.identity;

import java.time.LocalDateTime;
import java.util.*;
import org.springframework.data.domain.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

record UserView(int id, String username, String role, boolean enabled, LocalDateTime created_at) {
  static UserView of(Account a) {
    return new UserView(a.id, a.username, a.role, a.enabled, a.createdAt);
  }
}

record UserPage(List<UserView> users, long total, int page, int size) {}

record UserChange(String role, Boolean enabled) {}

@Service
class UserAdministration {
  private final Accounts accounts;
  private final Sessions sessions;
  private final JdbcTemplate sql;
  private final Passwords passwords;

  UserAdministration(Accounts accounts, Sessions sessions, JdbcTemplate sql, Passwords passwords) {
    this.accounts = accounts;
    this.sessions = sessions;
    this.sql = sql;
    this.passwords = passwords;
  }

  UserPage list(String query, int page, int size) {
    if (page < 0 || page > 1000000 || size < 1 || size > 100 || query.length() > 100)
      throw PublicFailure.invalid("分页或搜索参数无效");
    var result = accounts.findByUsernameContainingOrderByIdAsc(query, PageRequest.of(page, size));
    return new UserPage(
        result.map(UserView::of).getContent(), result.getTotalElements(), page, size);
  }

  private Account lockForAdmin(Principal actor, int target) {
    sql.queryForObject("SELECT id FROM account_admin_lock WHERE id=1 FOR UPDATE", Integer.class);
    var current = accounts.lockId(actor.id()).orElseThrow(PublicFailure::unauthorized);
    if (!current.enabled || current.version != actor.version() || !current.role.equals("admin"))
      throw PublicFailure.forbidden();
    return accounts.lockId(target).orElseThrow(() -> new PublicFailure(404, "NOT_FOUND", "用户不存在"));
  }

  private void invalidate(Principal actor, Account a, String operation) {
    a.version++;
    sessions.revoke(a.id);
    sql.update(
        "INSERT INTO account_admin_events(actor_id,target_id,operation,created_at) VALUES(?,?,?,?)",
        actor.id(),
        a.id,
        operation,
        Sessions.now());
  }

  @Transactional
  public UserView change(Principal actor, int id, UserChange change) {
    if (change.role() == null && change.enabled() == null)
      throw PublicFailure.invalid("请指定角色或账号状态");
    Account a = lockForAdmin(actor, id);
    String role = change.role() == null ? a.role : change.role();
    if (!Set.of("admin", "user").contains(role)) throw PublicFailure.invalid("角色无效");
    boolean enabled = change.enabled() == null ? a.enabled : change.enabled();
    if (role.equals(a.role) && enabled == a.enabled) return UserView.of(a);
    if (a.role.equals("admin") && a.enabled && (!role.equals("admin") || !enabled)) {
      if (a.id == actor.id() || accounts.countByEnabledTrueAndRole("admin") <= 1)
        throw new PublicFailure(409, "CONFLICT", "不能停用或降级当前管理员或最后一个可用管理员");
    }
    a.role = role;
    a.enabled = enabled;
    invalidate(actor, a, "account_changed");
    return UserView.of(a);
  }

  @Transactional
  public void reset(Principal actor, int id, String password) {
    Sessions.checkPassword(password);
    Account a = lockForAdmin(actor, id);
    a.passwordHash = passwords.hash(password);
    invalidate(actor, a, "password_reset");
  }
}
