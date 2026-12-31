ALTER TABLE account_admin_events
    ADD INDEX ix_admin_target_time (target_id, created_at, id),
    ADD INDEX ix_admin_time (created_at, id);

CREATE TABLE account_limit_policies (
    account_id INT NOT NULL PRIMARY KEY,
    run_requests_per_minute INT NULL CHECK (run_requests_per_minute BETWEEN 1 AND 600),
    uploads_per_hour INT NULL CHECK (uploads_per_hour BETWEEN 1 AND 1000),
    version BIGINT NOT NULL CHECK (version > 0),
    FOREIGN KEY (account_id) REFERENCES accounts(id)
) ENGINE=InnoDB;
