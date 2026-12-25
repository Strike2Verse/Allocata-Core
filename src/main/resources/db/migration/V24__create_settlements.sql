-- One row says that a tenant's charges of one day were settled: the platform fee was worked out and
-- posted to the ledger. The unique key on tenant and day is what stops a day from being settled twice,
-- even when two runs of the job meet.
CREATE TABLE settlements (
    id                    uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id             uuid        NOT NULL REFERENCES tenants (id),
    -- The day that was settled, in UTC.
    day                   date        NOT NULL,
    charge_count          integer     NOT NULL CHECK (charge_count > 0),
    -- The sum of the charges of the day. More than an integer can hold when many amounts add up.
    gross_cents           bigint      NOT NULL CHECK (gross_cents >= 0),
    -- The rate that was used, so the row still explains the fee after the setting changes.
    fee_percent           integer     NOT NULL CHECK (fee_percent BETWEEN 0 AND 100),
    fee_cents             integer     NOT NULL CHECK (fee_cents >= 0),
    -- The ledger transaction of the fee. It is empty only when the fee is 0, which the ledger refuses.
    ledger_transaction_id uuid,
    created_at            timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT uq_settlements_tenant_day UNIQUE (tenant_id, day),
    CONSTRAINT settlements_fee_is_in_the_ledger CHECK (fee_cents = 0 OR ledger_transaction_id IS NOT NULL)
);

-- A day is settled from the charges of one tenant between two moments. The index also holds the amount,
-- so the sum can be read from the index alone.
CREATE INDEX idx_charges_tenant_created
    ON charges (tenant_id, created_at) INCLUDE (amount_cents);
