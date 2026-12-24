-- A balance is the sum of the entries of one account, so the ledger is read by tenant and account.
-- The amount is stored in the index too, so the sum can be read from the index alone.
CREATE INDEX idx_ledger_entries_account
    ON ledger_entries (tenant_id, account) INCLUDE (amount_cents);
