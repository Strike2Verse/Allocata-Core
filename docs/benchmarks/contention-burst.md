# Contention burst: 1000 buyers, 5 seats

One real run of `bench/contention-burst.js`. The numbers below are copied from the k6 output
and from the database. Nothing is rounded in our favour, and the failed rule is listed as failed.

## Result in one line
**Correct, but too slow for the target.** Exactly 5 buyers got a seat and 995 were told it was
taken. No request failed. But p95 of the hold requests was **1.56 s**, and the rule was under 150 ms.

## What was run
| Item | Value |
|------|-------|
| Date | 2026-12-18 |
| Machine | One laptop, 4 CPU cores, about 8 GB memory |
| What ran on it | The app, PostgreSQL, PgBouncer, Redis, RabbitMQ and k6 (in Docker), all at the same time |
| App | `./mvnw spring-boot:run` with the `bench` profile |
| Rate limits | `RATE_LIMIT_REQUESTS` and `RATE_LIMIT_LOGIN_REQUESTS` set to 100000 (every request comes from one IP address) |
| Database | Empty at the start (`docker compose down -v`, then `up -d`) |
| k6 | `grafana/k6` Docker image, 100 virtual users, 1000 shared requests, 15 s at most |
| Data | 1000 fake buyers, 1 event on sale, 5 seats (`BenchSeedRunner`) |
| Runs | One. This is a single measurement, not an average |

## Pass rules
| Rule | Result | Measured |
|------|--------|----------|
| exactly 5 answers are 201 | passed | 5 |
| exactly 995 answers are `SEATS_SOLD_OUT` (422) | passed | 995 |
| no other answer, so no 500 | passed | 0 |
| seat list shows 5 seats HELD after the run | passed | 5 |
| every answer body has the expected shape | passed | 1000 of 1000 checks |
| hold requests failed under 1% | passed | 0.00% (0 of 1000) |
| p95 of hold requests under 150 ms | **failed** | **1.56 s** |

## Hold request times
| | Time |
|---|---|
| fastest | 33.92 ms |
| average | 707.13 ms |
| median | 592.75 ms |
| p90 | 1.25 s |
| p95 | 1.56 s |
| slowest | 3.26 s |

The burst took 7.6 s for 1000 hold requests (about 12.6 per second). The setup, which logs in the
1000 buyers, took about 70 s and is not part of these times.

## Checked directly after the run
| Check | Result |
|-------|--------|
| `seat_holds` in PostgreSQL | 5 rows, all `ACTIVE` |
| `seats` in PostgreSQL | 5 rows, all `HELD` |
| `free_seats` key in Redis | none, so no free seat is left |
| App log | no errors or exceptions |

## What this means
- The seat logic held under 1000 buyers at once: no seat was given twice, nobody got a seat that was
  taken, and the API, the database and Redis agree.
- The speed target was missed by a wide margin on this setup.
- We have **not** found out why it is slow. The machine ran the app, four services and k6 together on
  4 cores, so the times are probably worse than on a real server, but that is a guess and not
  something we measured. The cause is looked at in a separate step.
