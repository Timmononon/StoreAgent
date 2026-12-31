package storeagent.identity;

import jakarta.persistence.*;
import java.time.LocalDateTime;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

@Entity
@Table(name = "accounts")
class Account {
  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  Integer id;

  @Column(nullable = false, length = 100, updatable = false)
  String username;

  @Column(name = "password_hash", nullable = false, length = 255)
  String passwordHash;

  @Column(nullable = false, length = 20)
  String role;

  @Column(nullable = false)
  boolean enabled;

  @Column(name = "credential_version", nullable = false)
  long version;

  @Column(name = "created_at", nullable = false)
  // MySQL DATETIME stores UTC wall time. Avoid an extra conversion through the JVM time zone.
  @JdbcTypeCode(SqlTypes.LOCAL_DATE_TIME)
  LocalDateTime createdAt;

  protected Account() {}

  Account(String username, String passwordHash, String role) {
    this.username = username;
    this.passwordHash = passwordHash;
    this.role = role;
    enabled = true;
    createdAt = LocalDateTime.now(java.time.Clock.systemUTC());
  }
}
