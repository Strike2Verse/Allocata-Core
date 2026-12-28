# Allocata Core

A learning project: a seat booking backend built with Java and Spring Boot.
When many buyers click at once, each seat goes to one buyer only and is held for
10 minutes. A free seat goes to the next buyer on a waitlist, and each payment is
recorded in a balanced double-entry ledger. All data and payments are fake.

It was tested with 1000 buyers and 5 seats: exactly 5 got one. The speed target
was [not reached](#speed-test-results).

## Problems it deals with

| Problem | What goes wrong | Approach |
|---------|-----------------|----------|
| Double booking | Two buyers both see "1 seat left" and both get it | Atomic check-and-claim in a Redis Lua script |
| Dual write | The order is saved but its event is lost in a crash | Transactional outbox with a relay |
| Failing service | A broken message provider is called again and again | Circuit breaker, retries and a dead-letter queue |
| Money drift | Payments made at the same time leave wrong totals | Append-only double-entry ledger |
| Retry duplicates | A buyer double-clicks "Pay" and is charged twice | Idempotency-Key header |
| Overload | A bot floods the API when the sale opens | Rate limiting and connection pooling |

## Architecture

```mermaid
flowchart LR
    buyer([Buyer]) -->|hold a seat| api
    admin([Admin]) --> ui[Dashboard<br/>Next.js]
    ui --> api

    subgraph app [Spring Boot app]
        api[API]
        relay[Outbox relay]
        consumer[Consumer]
    end

    api -->|1. claim the seat| redis[(Redis)]
    api -->|2. save the hold and its event| pg[(PostgreSQL<br/>through PgBouncer)]
    relay -->|3. read waiting events| pg
    relay -->|4. publish| mq[[RabbitMQ]]
    mq -->|5. deliver| consumer
    consumer -->|promote the waitlist| pg
    consumer -->|behind a circuit breaker| provider[Fake notification provider]
    mq -.->|failed 5 times| dlq[[Dead-letter queue]]
```

**What happens when a buyer holds a seat:**
1. Redis decides in one step who gets the seat. A buyer who loses stops here.
2. PostgreSQL saves the hold and a `HOLD_CREATED` event in one transaction.
3. The outbox relay finds the waiting event.
4. It publishes the event to RabbitMQ.
5. The consumer reads it. When a hold ends, the consumer gives the seat to the
   next buyer on the waitlist, who then gets a (fake) message.

Redis also keeps the rate limits and the idempotency keys of holds. The admin's
live event stream is fed from RabbitMQ too.

The main choices, with the other options and what each one costs:
- [Claim seats with a Redis Lua script](docs/adr/0001-seat-claims-in-redis.md)
- [Send events through a transactional outbox](docs/adr/0002-transactional-outbox.md)
- [Record money in a double-entry ledger](docs/adr/0003-double-entry-ledger.md)
- [Use RabbitMQ as the message broker](docs/adr/0004-rabbitmq-as-the-broker.md)
- [Write the circuit breaker by hand](docs/adr/0005-hand-written-circuit-breaker.md)

## Tech Stack
Java 21 · Spring Boot · PostgreSQL 16 · Redis 7 · RabbitMQ · PgBouncer · Docker Compose · Next.js (dashboard)

## Quick start
You need [Docker Desktop](https://www.docker.com/products/docker-desktop/) (or
Docker Engine with Compose v2), [Git](https://git-scm.com/) and
[Java 21](https://adoptium.net/). Maven is included.

**1. Get the code and make your settings file**
```sh
git clone https://github.com/Strike2Verse/Allocata-Core.git
cd Allocata-Core
cp .env.example .env
```
In `.env`, replace every `change_me` with your own value. `JWT_SECRET` needs at
least 32 random characters. Git ignores `.env`; never commit it.

**2. Start the database, cache and queue**
```sh
docker compose up -d
docker compose ps
```
Wait until every service shows `(healthy)`, about 30 seconds.

**3. Start the app with fake demo users**
```sh
./mvnw spring-boot:run "-Dspring-boot.run.profiles=demo"
```
On Windows use `.\mvnw` instead of `./mvnw`. The database tables are created on
the first start.

**4. Try it**

| Page | Address |
|---|---|
| Health check, should say `UP` | http://localhost:8080/actuator/health |
| API documentation | http://localhost:8080/swagger-ui.html |

Log in as `arena-admin@example.com` or `arena-buyer1@example.com` with the
password `demo-password`. These accounts exist only with the `demo` profile, so
never use that profile on a server others can reach.

Stop the app with `Ctrl+C`. To use another port, set `SERVER_PORT` in `.env`.

### Local services
| Service | Port | Use |
|---------|------|-----|
| PostgreSQL | 5432 | Direct database access (admin, migrations) |
| PgBouncer | 6432 | Pooled database connections, used by the app |
| Redis | 6379 | Cache, rate limits and short-lived locks |
| RabbitMQ | 5672 | Messaging (AMQP) |
| RabbitMQ UI | 15672 | Management dashboard at http://localhost:15672, log in with the RabbitMQ user from `.env` |

All ports are bound to 127.0.0.1, so the services are reachable only from
this machine. To open one to other devices, remove the `127.0.0.1:` prefix
from its port in `docker-compose.yml`.

PostgreSQL and RabbitMQ create their users from `.env` on first start only.
To change a password later, reset the data with `docker compose down -v`.

### Logs

The console log is JSON, one object per line. A request's lines have the fields
`correlationId` and `traceId`, and so do the consumer's lines for the events that
request caused. To follow one request, search the log for its `X-Correlation-ID`
response header. `LOG_FORMAT` changes the layout (`logstash` by default, or `ecs`
or `gelf`); an empty value gives plain text.

### Live events

An admin can watch the events of their tenant as they happen. Log in as an admin,
put the token in `TOKEN`, and keep this running:

```bash
curl -N -H "Authorization: Bearer $TOKEN" http://localhost:8080/telemetry/events
```

Each event shows its type, id, time and correlation id. Events from before you
connected are not sent. A stream ends after 30 minutes; run the command again.

### Dashboard

A small web page for admins. It needs Node 20.9 or newer. Start the stack, then
start the app with the fake demo users:

```bash
SPRING_PROFILES_ACTIVE=demo ./mvnw spring-boot:run
```

In Windows Command Prompt, run `set SPRING_PROFILES_ACTIVE=demo` and then
`mvnw.cmd spring-boot:run`.

In a second terminal:

```bash
cd ui
npm ci
npm run dev
```

Open http://localhost:3000 and log in as `arena-admin@example.com` with the
password `demo-password`. These accounts exist only with the `demo` profile, so
never use that profile on a server others can reach. Set `ALLOCATA_API_URL` if
the app is not on `http://localhost:8080`.

### Chaos testing

Break a part of the app on purpose and watch it recover. It works only when the
app is started with the `chaos` profile. With the fake demo users:

```bash
SPRING_PROFILES_ACTIVE=demo,chaos ./mvnw spring-boot:run
```

Log in as an admin (see [Live events](#live-events) for `TOKEN`), then switch a
fault on for a number of seconds:

```bash
curl -X POST -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
  -d '{"fault": "PAUSE_CONSUMER", "seconds": 60}' http://localhost:8080/chaos/fault
```

| Fault | What happens |
|---|---|
| `SLOW_CONSUMER` | Each event waits 2 seconds before it is handled |
| `PAUSE_RELAY` | Events stay in the outbox |
| `PAUSE_CONSUMER` | Events wait in the queue |
| `FAIL_NOTIFICATIONS` | Every notification send fails |

The [dashboard](#dashboard) has the same switches as buttons (each fault for 60
seconds), lists the faults that are on and shows whether the notification
breaker is closed or open. A message is sent only when a buyer is promoted from a
waitlist, and the breaker looks at the last 20 calls. To see it open in a demo,
also set `ALLOCATA_BREAKER_WINDOWSIZE=2` when you start the app.

A fault ends by itself, after at most 5 minutes; `"seconds": 0` ends it at once.
A message that still fails after its retries goes to the dead-letter queue and
stays there. A fault affects the whole system, so never use the `chaos` profile
on a server others can reach.

### API examples
One buyer gets a seat and pays for it. Start the app with the `demo` profile
first. The commands are for bash (on Windows use Git Bash). Copy each id from the
answer before it; all your data is in the `data` field.

**1. Log in** and copy `access_token`:
```bash
curl -X POST http://localhost:8080/auth/login -H "Content-Type: application/json" \
  -d '{"email": "arena-buyer1@example.com", "password": "demo-password"}'
TOKEN=paste_the_access_token
```

**2. Find a seat.** Copy the `id` of the event, then the `id` of an `AVAILABLE` seat:
```bash
curl http://localhost:8080/events -H "Authorization: Bearer $TOKEN"
EVENT_ID=paste_the_event_id
curl http://localhost:8080/events/$EVENT_ID/seats -H "Authorization: Bearer $TOKEN"
SEAT_ID=paste_the_seat_id
```

**3. Hold the seat** for 10 minutes (201):
```bash
curl -X POST http://localhost:8080/events/$EVENT_ID/holds \
  -H "Authorization: Bearer $TOKEN" -H "Idempotency-Key: example-hold-1" \
  -H "Content-Type: application/json" -d "{\"seat_id\": \"$SEAT_ID\"}"
HOLD_ID=paste_the_hold_id
```

**4. Check out** (201). The order is `PENDING`:
```bash
curl -X POST http://localhost:8080/orders \
  -H "Authorization: Bearer $TOKEN" -H "Idempotency-Key: example-order-1" \
  -H "Content-Type: application/json" -d "{\"hold_id\": \"$HOLD_ID\"}"
ORDER_ID=paste_the_order_id
```

**5. Pay** (201). The payment is pretend:
```bash
curl -X POST http://localhost:8080/ledger/charges \
  -H "Authorization: Bearer $TOKEN" -H "Idempotency-Key: example-charge-1" \
  -H "Content-Type: application/json" -d "{\"order_id\": \"$ORDER_ID\"}"
```

Run step 5 again: you get the same charge with status 200, and no second payment.
A buyer can hold one seat per event, also after paying, so to start over use
another demo buyer (`arena-buyer2`) and new `Idempotency-Key` values.

### API documentation
With the app running, open http://localhost:8080/swagger-ui.html to read and try
the endpoints. Log in with `POST /auth/login`, then paste the token into
**Authorize**. The page needs no login, so set `API_DOCS_ENABLED=false` on a
public server.

Every response has the same shape. A failure carries one of these codes:

| Code | HTTP | Meaning |
|------|------|---------|
| `VALIDATION_FAILED` | 400 | The request is not valid; the message says why |
| `UNAUTHORIZED` | 401 | No valid token, or wrong login details |
| `FORBIDDEN` | 403 | Your role may not do this |
| `NOT_FOUND` | 404 | It does not exist, or you may not see it |
| `METHOD_NOT_ALLOWED` | 405 | The address exists, but not for this method |
| `INVALID_STATE_TRANSITION` | 409 | This status change is not allowed, for example closing a draft |
| `HOLD_ALREADY_EXISTS` | 409 | You already hold a seat for this event |
| `REQUEST_IN_PROGRESS` | 409 | The same request is still being processed |
| `SEATS_AVAILABLE` | 409 | A seat is free, so you cannot join the waitlist; hold the seat instead |
| `HOLD_EXPIRED` | 410 | The hold has ended or its time has run out |
| `SEATS_SOLD_OUT` | 422 | The seat you asked for is not available: it is taken, or the event is not on sale |
| `RATE_LIMITED` | 429 | Too many requests from your IP address; wait the seconds in the `Retry-After` header |
| `INTERNAL_ERROR` | 500 | A fault in the app; quote the `trace_id` when reporting it |

### Rate limits
Each IP address may make 100 requests a minute, and 10 login attempts a minute.
The next request is refused with `RATE_LIMITED` (429) and a `Retry-After`
header. `/actuator/health` is not counted. If Redis is down, requests are let
through. Change the limits with `RATE_LIMIT_REQUESTS`, `RATE_LIMIT_LOGIN_REQUESTS`
and `RATE_LIMIT_WINDOW_SECONDS` in `.env`. The app counts the address it is
connected to, so behind a proxy every caller would look the same until the app
is set up to read the real address.

### Stop and clean up
```sh
docker compose stop      # pause, keep containers and data
docker compose down      # remove containers, keep data in volumes
docker compose down -v   # remove containers and all data
```
To remove the downloaded images as well, use
`docker compose down -v --rmi all`.

## Speed test results
1000 fake buyers ask for 5 seats at the same moment
([`bench/contention-burst.js`](bench/contention-burst.js), run with k6).

| Rule | Result |
|---|---|
| Exactly 5 buyers get a seat, 995 are told it is taken | passed |
| No request fails | passed |
| 95 of 100 hold requests answer in under 150 ms (p95) | **missed: 286.86 ms** |

This is the last run, a single one, on a laptop with 2 CPU cores that ran the
app, its services and k6 at the same time. The first run measured 1.56 s. A
larger database pool made a clear difference; why the target is still missed has
not been found. All runs are in
[the results file](docs/benchmarks/contention-burst.md), and
[bench/README.md](bench/README.md) says how to run the test.

## What I would improve next
- **Speed:** find out where the time goes, with the load sent from another
  machine and more than one run.
- **Refunds:** the ledger can reverse a payment, but there is no refund endpoint.
- **Failed messages:** add a way to send dead letters and failed outbox events
  again.
- **Old data:** delete sent outbox events after a while.
- **Dashboard:** add automated tests and build it in CI.
- **Slow tests:** the full run takes about 20 to 30 minutes; share the containers
  between test classes.

## Status
All 44 phases are done, except two that were skipped because earlier phases had
covered most of them. What is built:

- **Booking:** events and seats, a 10 minute hold, checkout, pretend payment,
  hold expiry and a first come, first served waitlist
- **Accounts:** login with a signed token, buyer and admin roles, and each
  organizer sees only their own data
- **Reliability:** outbox, RabbitMQ with retries and a dead-letter queue, a
  circuit breaker and idempotency keys
- **Money:** a double-entry ledger, a daily platform fee and an hourly check of
  the ledger against the charges
- **Watching it:** JSON logs, a live event stream, a small dashboard and chaos
  testing
- **Quality:** tests on real PostgreSQL, Redis and RabbitMQ containers, run by
  GitHub Actions on pull requests

Refunds, a message when an order is paid and a real email or SMS provider are not
built. The full checklist and the decisions made along the way are in
[docs/PROGRESS.md](docs/PROGRESS.md).

## License
MIT. See [LICENSE](LICENSE).
