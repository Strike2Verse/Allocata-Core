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
| Machine | One laptop, 2 CPU cores (4 threads), about 8 GB memory |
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
  2 cores (4 threads), so the times are probably worse than on a real server, but that is a guess and not
  something we measured. The cause is looked at in a separate step.

---

# Experiment 1: database pool 5 to 20

The same test was run again with one change: the app's database pool was raised from 5 to 20
connections (`SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE=20`, no code change). Everything else is the
same as the first run: same laptop, empty database, rate limits raised, one run.

## The two runs side by side
| | Run 1: pool 5 | Run 2: pool 20 |
|---|---|---|
| Date | 2026-12-18 | 2026-12-18 |
| Holds made (201) | 5 | 5 |
| Seat taken (422) | 995 | 995 |
| Other answers | 0 | 0 |
| Seats HELD after the run | 5 | 5 |
| Failed hold requests | 0.00% | 0.00% |
| Hold p95 (rule: under 150 ms) | **1.56 s, failed** | **501.04 ms, failed** |
| Hold p90 | 1.25 s | 335.49 ms |
| Hold average | 707.13 ms | 208.33 ms |
| Hold median | 592.75 ms | 174.02 ms |
| Hold slowest | 3.26 s | 751.31 ms |
| Time for the 1000 hold requests | 7.6 s | 2.3 s |

## Checked directly after run 2
| Check | Result |
|-------|--------|
| `seat_holds` in PostgreSQL | 5 rows, all `ACTIVE` |
| `seats` in PostgreSQL | 5 rows, all `HELD` |
| `free_seats` key in Redis | none |
| App log | no errors or exceptions |

## What this means
- Raising the pool made the requests much faster: p95 went from 1.56 s to 501 ms, about three times
  faster, and the average from 707 ms to 208 ms. So the small pool was a large part of the slowness.
- The answers stayed correct: still exactly 5 holds and 995 refusals.
- **The p95 rule is still failed.** 501 ms is more than three times the 150 ms target.
- Each number is one run. We have not repeated either run, so we do not know how much a run varies
  from one try to the next. The pool setting itself was passed in as an environment variable, and
  the app log does not print it, so the size of the change is shown only by the faster times.
- We have not yet found what is left of the slowness. The laptop still runs the app, four services and k6
  together, and each hold request still reads the event and the seat from the database before Redis
  decides. Those are guesses, not measurements.

---

# Repeat run: the new default pool of 20

The pool default is now 20 in `application.yml` (`DB_POOL_SIZE`, step 5 of Phase 20), so this run used no
environment override. It is the same test on the same laptop with an empty database and the rate limits
raised. It is a repeat of run 2, to see how much a run varies.

## Runs 2 and 3 side by side (both with a pool of 20)
| | Run 2 | Run 3 (repeat) |
|---|---|---|
| Holds made (201) | 5 | 5 |
| Seat taken (422) | 995 | 995 |
| Other answers | 0 | 0 |
| Seats HELD after the run | 5 | 5 |
| Failed hold requests | 0.00% | 0.00% |
| Hold p95 (rule: under 150 ms) | 501.04 ms, failed | 500.92 ms, failed |
| Hold p90 | 335.49 ms | 411.80 ms |
| Hold average | 208.33 ms | 237.98 ms |
| Hold median | 174.02 ms | 196.19 ms |
| Hold slowest | 751.31 ms | 974.01 ms |
| Time for the 1000 hold requests | 2.3 s | 2.7 s |

## Checked directly after run 3
| Check | Result |
|-------|--------|
| `seat_holds` in PostgreSQL | 5 rows, all `ACTIVE` |
| `seats` in PostgreSQL | 5 rows, all `HELD` |
| `free_seats` key in Redis | none |
| App log | no errors or exceptions |

## What this means
- The result held: the pool of 20 gives a p95 of about 500 ms (501.04 ms and 500.92 ms). Run 1 with a
  pool of 5 gave 1.56 s.
- The other numbers moved a little between the two runs: the average, median and slowest were somewhat
  higher in run 3. Two runs are not many, so we only say that p95 matched closely and the rest varied by
  tens of milliseconds.
- The answers were correct in every run: exactly 5 holds and 995 refusals, with the database and Redis
  agreeing.
- **The p95 rule is still failed**, at about 500 ms against 150 ms. A pool of 20 is not enough on its own.
- We have not found what is left of the slowness.
