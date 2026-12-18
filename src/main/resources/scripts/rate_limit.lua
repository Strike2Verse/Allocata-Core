-- Count one request of one caller in a sliding window, in a single uninterruptible step inside Redis.
-- KEYS[1] = sorted set of the recent requests of this caller (score = time in milliseconds)
-- ARGV[1] = most requests allowed in the window
-- ARGV[2] = window length in milliseconds
-- ARGV[3] = a unique id for this request, so two requests in the same millisecond both count
-- Returns 0 when the request is allowed, or the milliseconds to wait before it would be.

-- Redis keeps the clock, so every app instance counts with the same time.
local time = redis.call("TIME")
local now = time[1] * 1000 + math.floor(time[2] / 1000)

-- Forget the requests that have left the window.
redis.call("ZREMRANGEBYSCORE", KEYS[1], 0, now - ARGV[2])

-- At the limit: say how long until the oldest request leaves the window. A refused request is not counted.
if redis.call("ZCARD", KEYS[1]) >= tonumber(ARGV[1]) then
    local oldest = redis.call("ZRANGE", KEYS[1], 0, 0, "WITHSCORES")
    return math.max(1, oldest[2] + ARGV[2] - now)
end

redis.call("ZADD", KEYS[1], now, ARGV[3])
-- A caller who stops sending leaves nothing behind.
redis.call("PEXPIRE", KEYS[1], ARGV[2])
return 0
