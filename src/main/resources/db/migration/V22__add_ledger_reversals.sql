-- A reversal is a new ledger transaction that undoes an older one. Its rows name the transaction
-- they undo. Rows that are not reversals leave the column empty.
-- Adding a column does not change any existing row, so the append-only triggers are not involved.
ALTER TABLE ledger_entries ADD COLUMN reverses_transaction_id uuid;

-- A transaction cannot undo itself.
ALTER TABLE ledger_entries ADD CONSTRAINT ledger_entries_reversal_is_another_transaction
    CHECK (reverses_transaction_id IS NULL OR reverses_transaction_id <> transaction_id);

-- A transaction can be reversed once. The rows of one reversal share the transaction they undo, so
-- the account is part of the key: each account of the original appears once in its reversal. This
-- holds for every transaction that posts each account once, which is what LedgerService writes.
CREATE UNIQUE INDEX uq_ledger_entries_one_reversal
    ON ledger_entries (tenant_id, reverses_transaction_id, account)
    WHERE reverses_transaction_id IS NOT NULL;
