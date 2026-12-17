-- For optimistic locking: two changes to one event at the same moment cannot both be saved.
-- Existing events start at 0, like seats.
ALTER TABLE events ADD COLUMN version integer NOT NULL DEFAULT 0;
