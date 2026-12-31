-- Searching one operator across all accounts needs its own ordered access path.
-- The global time index can require thousands of row lookups for a sparse operator.
CREATE INDEX ix_admin_actor_time ON account_admin_events(actor_id, created_at, id);
