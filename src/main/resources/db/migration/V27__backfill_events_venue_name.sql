-- Backfill step of renaming events.venue to venue_name: fills the rows written before the app wrote both columns.
-- One statement is enough for a small table. A large one would be filled in batches, so that no rows stay
-- locked for long.
UPDATE events
   SET venue_name = venue
 WHERE venue_name IS NULL;
