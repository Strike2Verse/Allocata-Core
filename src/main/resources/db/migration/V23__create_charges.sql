-- One charge pays one order. The row also keeps the Idempotency-Key of the request, so a repeat can
-- be recognised in the same transaction that makes the payment and can never charge twice.
CREATE TABLE charges (
    id                    uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id             uuid        NOT NULL REFERENCES tenants (id),
    user_id               uuid        NOT NULL REFERENCES users (id),
    -- An order is paid at most once.
    order_id              uuid        NOT NULL UNIQUE REFERENCES orders (id),
    amount_cents          integer     NOT NULL CHECK (amount_cents >= 0),
    -- The ledger transaction that recorded the money. It is empty only for a free order, which
    -- moves no money. It is not a foreign key, because the ledger keeps many rows for one id.
    ledger_transaction_id uuid,
    idempotency_key       text        NOT NULL,
    created_at            timestamptz NOT NULL DEFAULT now(),
    -- A key belongs to one buyer of one tenant, like the keys of the hold endpoint.
    CONSTRAINT uq_charges_key UNIQUE (tenant_id, user_id, idempotency_key),
    -- Money that was paid must be in the ledger.
    CONSTRAINT charges_paid_money_is_in_the_ledger CHECK (amount_cents = 0 OR ledger_transaction_id IS NOT NULL)
);
