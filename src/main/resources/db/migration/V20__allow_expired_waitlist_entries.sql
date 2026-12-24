-- A promoted buyer who does not take the seat in time is EXPIRED, and the seat goes to the next buyer.
ALTER TABLE waitlist_entries DROP CONSTRAINT waitlist_entries_status_check;
ALTER TABLE waitlist_entries ADD CONSTRAINT waitlist_entries_status_check
    CHECK (status IN ('WAITING', 'PROMOTED', 'CANCELLED', 'EXPIRED'));
