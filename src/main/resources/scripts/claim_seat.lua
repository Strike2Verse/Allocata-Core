-- Claim one free seat for one buyer in a single uninterruptible step inside Redis.
-- KEYS[1] = free seats set for the event
-- KEYS[2] = set of buyers who already hold a seat for the event
-- ARGV[1] = seat id to claim
-- ARGV[2] = buyer id claiming the seat

-- Check the buyer first so someone who already holds a seat gets -2 without touching free_seats.
if redis.call("SISMEMBER", KEYS[2], ARGV[2]) == 1 then
    return -2
end

-- Try removing the seat from the free set; 0 means it was missing or already taken.
if redis.call("SREM", KEYS[1], ARGV[1]) == 0 then
    return -1
end

-- Record that this buyer now holds a seat for the event.
redis.call("SADD", KEYS[2], ARGV[2])
return 1
