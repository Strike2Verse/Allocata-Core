# 1. Claim seats with a Redis Lua script

## Problem
Many buyers ask for the same few seats at the same moment. Each seat must go to
one buyer only, and each buyer may hold one seat per event. Most requests lose,
so losing should be cheap.

## Choice
A Lua script (`claim_seat.lua`) checks and claims in one step inside Redis. Redis
runs a script without letting another command in between, so two buyers cannot
both get the seat.

PostgreSQL still saves the hold and stays the record. A unique index allows one
active hold per seat. If saving fails, the claim in Redis is undone. The sets in
Redis are rebuilt from the database when the app starts.

## Other options
- **PostgreSQL advisory locks, or row locks.** All the data would stay in one
  place, but every request, also a losing one, would need a database connection.
  This was not built here, so the two were never compared by a speed test.

## Cost
- There are now two stores, and they can disagree. If the app stops between the
  claim and the database commit, the seat is not offered again until a restart.
- A seat cannot be held while Redis is down.
- The claim is fast, but the whole hold request still misses its speed target.
  See the [speed test results](../benchmarks/contention-burst.md).
