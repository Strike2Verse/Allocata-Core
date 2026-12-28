# 3. Record money in a double-entry ledger

## Problem
Money records must be correct when many payments happen at once, and it must be
possible to see afterwards what happened.

## Choice
Every money movement is one ledger transaction with rows that add up to zero, in
whole cents. PostgreSQL enforces it: rows cannot be changed or deleted, and a
transaction that does not balance is refused at commit. A balance is never
stored; it is the sum of the rows. A mistake is fixed by a reversal, which can be
done once.

## Other options
- **A balance column that is updated.** Reading is quick, but every payment waits
  for the same row, and the history is lost.
- **Only a table of payments.** Less work, but nothing checks that money came from
  somewhere and went somewhere.

Neither was built here.

## Cost
- Each movement needs at least two rows, and reading a balance gets slower as the
  rows grow.
- A wrong row stays visible for ever, next to its reversal.
- There is no currency column and no refund endpoint yet.
