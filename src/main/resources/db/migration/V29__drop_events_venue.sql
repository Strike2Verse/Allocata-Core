-- Contract step of renaming events.venue to venue_name. No version of the app that may still be running
-- reads or writes venue, and its values were copied, so the column is dropped. This cannot be undone
-- without a backup.
ALTER TABLE events
    DROP COLUMN venue;
