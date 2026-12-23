-- When a failed event may be tried again. Existing rows are due at once.
ALTER TABLE outbox_events
    ADD COLUMN next_attempt_at timestamptz NOT NULL DEFAULT now();
