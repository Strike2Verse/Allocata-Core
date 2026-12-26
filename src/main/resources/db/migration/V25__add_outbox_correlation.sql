-- The ids of the request or scheduled run that wrote the event, so the relay and the consumer can log
-- under them later. Both are optional: rows that exist already, and events written outside a request
-- or a run, have none. The checks keep out anything that is not a safe id, so a value cannot fake a log line.
ALTER TABLE outbox_events
    ADD COLUMN correlation_id text,
    ADD COLUMN trace_id text,
    ADD CONSTRAINT outbox_events_correlation_id_safe CHECK (correlation_id ~ '^[A-Za-z0-9._-]{1,64}$'),
    ADD CONSTRAINT outbox_events_trace_id_safe CHECK (trace_id ~ '^[0-9a-f]{32}$');
