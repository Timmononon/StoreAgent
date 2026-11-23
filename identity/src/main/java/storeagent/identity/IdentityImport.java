package storeagent.identity;

import java.sql.*;
import java.time.LocalDateTime;
import java.util.*;
import org.flywaydb.core.Flyway;

/** Offline import from a detached PostgreSQL copy. Never prints credentials or account records. */
final class IdentityImport {
  private static final String USERS = "id,username,password_hash,role,created_at";
  private static final String SESSIONS = "token_hash,user_id,created_at,expires_at,revoked_at";

  static String env(String name) {
    String value = System.getenv(name);
    if (value == null || value.isBlank()) throw new IllegalStateException("Missing " + name);
    return value;
  }

  static void run(boolean copy) throws SQLException {
    String url = env("IDENTITY_JDBC_URL"),
        user = env("IDENTITY_DB_USER"),
        pw = env("IDENTITY_DB_PASSWORD");
    Flyway.configure().dataSource(url, user, pw).load().migrate();
    if (!copy) return;
    try (Connection pg =
            DriverManager.getConnection(
                env("MIGRATION_JDBC_URL"), env("MIGRATION_DB_USER"), env("MIGRATION_DB_PASSWORD"));
        Connection my = DriverManager.getConnection(url, user, pw)) {
      pg.setAutoCommit(false);
      my.setAutoCommit(false);
      String expected = env("MIGRATION_COPY_NAME");
      if (!expected.matches("storeagent_identity_(stage|live)_[0-9a-z_]+")
          || !pg.getCatalog().equals(expected))
        throw new IllegalStateException("Use a detached migration database");
      try (Statement g = pg.createStatement();
          Statement m = my.createStatement()) {
        g.execute("LOCK TABLE users,refresh_tokens IN ACCESS EXCLUSIVE MODE");
        boolean empty = count(m, "accounts") == 0 && count(m, "refresh_sessions") == 0;
        long accounts =
            transfer(
                pg,
                my,
                "SELECT " + USERS + " FROM users ORDER BY id",
                "accounts",
                USERS,
                "id",
                empty);
        long sessions =
            transfer(
                pg,
                my,
                "SELECT " + SESSIONS + " FROM refresh_tokens ORDER BY token_hash",
                "refresh_sessions",
                SESSIONS,
                "token_hash",
                empty);
        if (count(m, "accounts") != accounts || count(m, "refresh_sessions") != sessions)
          throw new IllegalStateException("Extra rows in destination");
        if (accounts > 0
            && scalar(
                    m,
                    "SELECT COUNT(*) FROM accounts WHERE enabled=0 OR credential_version<>0 OR role"
                        + " NOT IN ('admin','user')")
                != 0) throw new IllegalStateException("Destination already in use");
        // MySQL commits DDL implicitly. Rows have already been verified.
        my.commit();
        long next = scalar(g, "SELECT last_value+1 FROM users_id_seq");
        m.execute("ALTER TABLE accounts AUTO_INCREMENT=" + Math.max(1, next));
        g.execute(
            "CREATE TABLE IF NOT EXISTS identity_import_receipt (id integer primary key,accounts"
                + " bigint not null,sessions bigint not null)");
        try (var ins =
            pg.prepareStatement(
                "INSERT INTO identity_import_receipt VALUES (1,?,?) ON CONFLICT(id) DO UPDATE SET"
                    + " accounts=excluded.accounts,sessions=excluded.sessions")) {
          ins.setLong(1, accounts);
          ins.setLong(2, sessions);
          ins.executeUpdate();
        }
        pg.commit();
        System.out.println(
            "Verified identical IDs, names, role, password hashes, session hashes and timestamps"
                + " for "
                + accounts
                + " accounts and "
                + sessions
                + " sessions.");
      }
    }
  }

  private static long scalar(Statement s, String query) throws SQLException {
    try (ResultSet r = s.executeQuery(query)) {
      r.next();
      return r.getLong(1);
    }
  }

  private static long count(Statement s, String table) throws SQLException {
    return scalar(s, "SELECT COUNT(*) FROM " + table);
  }

  private static long transfer(
      Connection pg,
      Connection my,
      String query,
      String table,
      String columns,
      String key,
      boolean empty)
      throws SQLException {
    String[] names = columns.split(",");
    long count = 0;
    String marks = String.join(",", Collections.nCopies(names.length, "?"));
    try (Statement read = pg.createStatement();
        ResultSet src = read.executeQuery(query);
        PreparedStatement insert =
            my.prepareStatement(
                "INSERT INTO " + table + "(" + columns + ") VALUES (" + marks + ")");
        PreparedStatement check =
            my.prepareStatement("SELECT " + columns + " FROM " + table + " WHERE " + key + "=?")) {
      while (src.next()) {
        Object[] values = new Object[names.length];
        for (int i = 0; i < names.length; i++) {
          String n = names[i];
          values[i] =
              n.endsWith("_at") ? src.getObject(i + 1, LocalDateTime.class) : src.getObject(i + 1);
          insert.setObject(i + 1, values[i]);
        }
        if (table.equals("accounts")) {
          String h = (String) values[2];
          if (!(h.startsWith("pbkdf2_sha256$")
              || h.startsWith("$2")
              || h.startsWith("$bcrypt-sha256$")))
            throw new IllegalStateException("Unsupported credential format");
        }
        if (empty) insert.executeUpdate();
        check.setObject(1, values[0]);
        try (ResultSet dst = check.executeQuery()) {
          if (!dst.next()) throw new IllegalStateException("Missing row in " + table);
          for (int i = 0; i < names.length; i++) {
            Object got =
                names[i].endsWith("_at")
                    ? dst.getObject(i + 1, LocalDateTime.class)
                    : dst.getObject(i + 1);
            if (!Objects.equals(values[i], got))
              throw new IllegalStateException("Mismatch in " + table + "." + names[i]);
          }
        }
        count++;
      }
    }
    return count;
  }
}
