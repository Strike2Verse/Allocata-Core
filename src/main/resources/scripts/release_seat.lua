-- Undo a claim in a single uninterruptible step inside Redis.
-- KEYS[1] = free seats set for the event
-- KEYS[2] = set of buyers who already hold a seat for the event
-- ARGV[1] = seat id to give back
-- ARGV[2] = buyer id that claimed the seat

-- A buyer who holds nothing has no claim to undo, so the free set must not change.
if redis.call("SREM", KEYS[2], ARGV[2]) == 0 then
    return 0
end

-- Make the seat claimable again.
redis.call("SADD", KEYS[1], ARGV[1])
return 1
