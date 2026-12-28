-- Expand step of renaming events.venue to venue_name. The column may be empty, so a version of the app
-- that does not know it can still add events. It is filled by a later step.
ALTER TABLE events
    ADD COLUMN venue_name text;
