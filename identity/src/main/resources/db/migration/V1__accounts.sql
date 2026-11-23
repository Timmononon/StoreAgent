CREATE TABLE accounts (
    id INT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    username VARCHAR(100) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL UNIQUE,
    password_hash VARCHAR(255) CHARACTER SET ascii NOT NULL,
    role VARCHAR(20) NOT NULL CHECK (role IN ('user','admin')),
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    credential_version BIGINT NOT NULL DEFAULT 0,
    created_at DATETIME(6) NOT NULL
) ENGINE=InnoDB;
CREATE TABLE refresh_sessions (
    token_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    user_id INT NOT NULL,
    created_at DATETIME(6) NOT NULL,
    expires_at DATETIME(6) NOT NULL,
    revoked_at DATETIME(6),
    FOREIGN KEY (user_id) REFERENCES accounts(id),
    INDEX ix_session_user(user_id,revoked_at), INDEX ix_session_expiration(expires_at)
) ENGINE=InnoDB;
CREATE TABLE account_admin_lock (id INT PRIMARY KEY) ENGINE=InnoDB;
INSERT INTO account_admin_lock VALUES (1);
CREATE TABLE account_admin_events (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY, actor_id INT NOT NULL,
    target_id INT NOT NULL, operation VARCHAR(64) NOT NULL, created_at DATETIME(6) NOT NULL
) ENGINE=InnoDB;
