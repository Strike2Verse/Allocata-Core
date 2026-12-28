# 5. Write the circuit breaker by hand

## Problem
When a service such as the notification provider is down, calling it again and
again wastes time and can slow the rest of the app.

## Choice
A small class of our own, `CircuitBreaker`, so that its states are clear and can
be learned and tested.

| State | What happens |
|---|---|
| Closed | Calls go through. It remembers the last 20. When more than half of a full set of 20 failed, it opens |
| Open | Calls are refused at once for 30 seconds |
| Half open | After the 30 seconds, one call is let through as a test (the canary). The others are refused |

**How it closes again:** if the canary works, the breaker closes and forgets the
old calls, so old failures cannot open it again at once. If the canary fails, it
opens for another 30 seconds. No timer runs: the change happens when the next
call arrives.

## Other options
- **A library such as Resilience4j.** It has more features and more users. It was
  not tried here.

## Cost
- We have to maintain and test it ourselves.
- It counts calls, not time, so fewer than 20 calls can never open it.
- Its state lives in memory: each app instance has its own, and a restart forgets
  it.
- The retries of a message take about 15 seconds, less than the 30 second
  cooldown, so a longer outage sends messages to the dead-letter queue.
