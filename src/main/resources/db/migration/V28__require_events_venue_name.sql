-- Stop-old-writes step of renaming events.venue to venue_name. The app no longer writes venue, so it may be empty,
-- and venue_name is now required. The update fills any row that was left without a value, so that the
-- requirement cannot fail.
UPDATE events
   SET venue_name = venue
 WHERE venue_name IS NULL;

ALTER TABLE events
    ALTER COLUMN venue DROP NOT NULL,
    ALTER COLUMN venue_name SET NOT NULL;
