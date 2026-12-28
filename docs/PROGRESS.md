# Progress

## Current position
| Phases | Status |
|---|---|
| 1 to 39 | Complete |
| 40 and 41 | Skipped (see below) |
| 42 and 43 | Complete |
| 44 | README complete. Next: tag `v1.0.0` |

## Phase 1: Workstation, Git and project skeleton
- [x] Checked tools: Java 21.0.12.1 (Temurin), Docker 29.9.2, Git 2.38.1, Node 20.11.1, VS Code 1.143.1
- [x] Verified the Docker engine with `hello-world`
- [x] Added `.gitignore` (PR #1)
- [x] Added README outline and problem statement (PR #2)
- [x] Added `.env.example` with placeholder settings
- [x] Added `.gitattributes` for consistent line endings
- [x] Docker Compose service: Postgres (16.15, healthcheck with `pg_isready`)
- [x] Docker Compose service: Redis (7.4.12, AOF persistence, healthcheck with `redis-cli ping`)
- [x] Docker Compose service: RabbitMQ (4.4.0 with management UI on 15672, fixed hostname, healthcheck with `rabbitmq-diagnostics ping`)
- [x] Docker Compose service: PgBouncer (1.26.1 on 6432, transaction pooling, starts after healthy Postgres, healthcheck with `pg_isready`)
- [x] Whole stack running and verified (fresh `down -v` + `up -d`, all 4 services healthy)
- [x] README: Getting Started (prerequisites, env setup, start and checks, ports, cleanup)

## Phase 2: Spring Boot app connected to the stack
- [x] Spring Boot skeleton (Spring Boot 4.1.2, Java 21, Maven wrapper 3.10.0, Web, Actuator health on 8080)
- [x] Configuration from environment variables (`.env` imported by Spring, `SERVER_PORT` with 8080 default, no secrets committed)
- [x] Database connection through PgBouncer (6432) (JDBC and Hikari pool, `prepareThreshold=0`, health `db` is `UP`, goes `DOWN` when PgBouncer stops)
- [x] Flyway migrations directly on Postgres (5432), empty baseline (`V1__baseline` applied, `flyway_schema_history` has 1 row, separate Flyway connection bypasses PgBouncer)
- [x] Redis and RabbitMQ connections, all health checks `UP` (Redis and AMQP starters, host and port from env with localhost defaults, RabbitMQ credentials reused from `.env`, health shows `db`, `redis` and `rabbit` as `UP`)
- [x] README: how to run the app (Java 21 prerequisite, run with the Maven wrapper, health check and Flyway history check)

## Phase 3: Database basics, tenants and users
Flyway itself was set up in Phase 2, so this phase starts from the empty baseline.
- [x] Automated test that all migrations run on an empty database (Testcontainers with `postgres:16-alpine`, same image as compose, Flyway runs directly on a throwaway container, checks the applied count matches the migration files, nothing pending and no failed rows)
- [x] Migration: `tenants` table (organizers that own events) (`V2__create_tenants`, uuid primary key with `gen_random_uuid()`, `name`, unique `slug`, `created_at` as `timestamptz`)
- [x] Migration: `users` table with `tenant_id`, role (ADMIN or BUYER) and a unique email per tenant (`V3__create_users`, foreign key to `tenants`, role as `text` with a check, unique `(tenant_id, email)`, no password hash until the auth phase, email case handled in the app later)

## Phase 4: Events and seats
Event is the asset and seat is the item. Both tables are plain data; holds and orders come in Phase 5.
- [x] Migration: `events` table (`tenant_id` foreign key, `name`, `venue`, `starts_at`, `status` as DRAFT, ON_SALE or CLOSED with a check, index on `tenant_id`) (`V4__create_events`, status defaults to DRAFT, `created_at` as `timestamptz`, `idx_events_tenant_id`)
- [x] Migration: `seats` table (`tenant_id` and `event_id` foreign keys, `label`, `price_cents` with a check of 0 or more, `status` as AVAILABLE, HELD or SOLD with a check, `version` for optimistic locking, unique `(event_id, label)`) (`V5__create_seats`, status defaults to AVAILABLE, `version` defaults to 0, `price_cents` as `integer`)
- [x] Indexes on `tenant_id` and `event_id` for the lookups the API will make (`V6__create_seat_indexes` adds `idx_seats_tenant_id`; no separate `event_id` index because the unique `(event_id, label)` constraint already has one that starts with `event_id`)
- [x] Test that foreign keys, status checks, negative prices and the unique seat label reject bad data (`SeatConstraintsTest`, 10 tests on a throwaway `postgres:16-alpine` container, checks the Postgres error code of each rejection: 23503 foreign key, 23514 check, 23505 unique; also proves a price of 0 and the same label in a different event are accepted)
- [x] Update this file with what was built and any decisions (Phase 4 built: `events`, `seats` and their indexes in V4 to V6, all rules enforced by the database and covered by tests; 12 tests pass in total; decisions are listed under Decisions)

## Phase 5: Holds, orders and waitlist
Hold is the lease, order is the checkout. All three tables are plain data with rules enforced by the database; the hold logic, expiry and promotion come in later phases.
- [x] Migration: `seat_holds` table (`tenant_id`, `seat_id` and `user_id` foreign keys, `status` as ACTIVE, EXPIRED, RELEASED or CONVERTED with a check, `expires_at`, `created_at`) (`V7__create_seat_holds`, status defaults to ACTIVE)
- [x] Partial unique index so a seat has at most one ACTIVE hold, plus an index on `expires_at` for the later expiry sweep (`V8__create_seat_hold_indexes`, `uq_seat_holds_active_seat` and `idx_seat_holds_expires_at`)
- [x] Test that a second active hold on the same seat is rejected, while a new hold is accepted after the first one is released (`SeatHoldConstraintsTest`, 5 tests on a throwaway `postgres:16-alpine` container: first active hold accepted, second active hold on the same seat rejected with 23505, new active hold accepted after the first is released, active holds on different seats accepted, many EXPIRED, RELEASED and CONVERTED holds on one seat accepted)
- [x] Migration: `orders` table (`tenant_id`, `user_id`, `seat_id` and `hold_id` foreign keys, `price_cents` with a check of 0 or more, `status` as PENDING, PAID or CANCELLED with a check, unique `hold_id` so one hold makes one order) (`V9__create_orders`, status defaults to PENDING, `price_cents` as `integer`, `created_at` as `timestamptz`)
- [x] Test that foreign keys, status checks, negative prices and a second order for the same hold reject bad data (`OrderConstraintsTest`, 9 tests on a throwaway `postgres:16-alpine` container: valid order accepted, unknown tenant, user, seat or hold rejected with 23503, unknown status and negative price rejected with 23514, second order for the same hold rejected with 23505, price of 0 accepted)
- [x] Migration: `waitlist_entries` table (`tenant_id`, `event_id` and `user_id` foreign keys, `status` as WAITING, PROMOTED or CANCELLED with a check, unique `(event_id, user_id)` so one spot per user per event) (`V10__create_waitlist_entries`, status defaults to WAITING, `created_at` as `timestamptz` records join order)
- [x] Test that a user cannot join the same event waitlist twice (`WaitlistConstraintsTest`, 7 tests on a throwaway `postgres:16-alpine` container: first entry accepted, same user joining the same event twice rejected with 23505, same user on a different event and a different user on the same event accepted, unknown event or user rejected with 23503, unknown status rejected with 23514)
- [x] Update this file with what was built and any decisions (Phase 5 built: `seat_holds`, `orders` and `waitlist_entries` in V7 to V10, all rules enforced by the database and covered by tests; 33 tests pass in total; decisions are listed under Decisions)

## Phase 6: Outbox and ledger tables
The outbox records events to publish later, and the ledger records money as double-entry rows nobody can change. Both are plain data with rules enforced by the database; the relay, publishing and charge logic come in later phases.
- [x] Migration: `outbox_events` table (`tenant_id` foreign key, event type, aggregate id, `payload` as `jsonb`, `status` as PENDING, SENT or FAILED with a check, attempt count, `created_at`) (`V11__create_outbox_events`, status defaults to PENDING, `attempts` defaults to 0, no foreign key on `aggregate_id` because it can point to different tables)
- [x] Partial index on PENDING outbox rows so the later relay finds unsent events fast (`V12__create_outbox_indexes`, `idx_outbox_events_pending` on `created_at` where status is PENDING)
- [x] Test that the outbox rejects an unknown tenant, an unknown status and a payload that is not valid JSON (`OutboxConstraintsTest`, 8 tests on a throwaway `postgres:16-alpine` container: valid event accepted with the PENDING and 0 defaults, SENT and FAILED accepted, unknown tenant rejected with 23503, unknown status with 23514, invalid JSON with 22P02, missing payload, type or aggregate id with 23502)
- [x] Migration: `ledger_entries` table (`tenant_id` foreign key, transaction id, account, signed `amount_cents` as integer, `created_at`) (`V13__create_ledger_entries`, positive is a debit and negative is a credit, no foreign key on `transaction_id` because it only groups rows)
- [x] Trigger that blocks UPDATE and DELETE on ledger rows (`V14__block_ledger_changes`, error code `LG001`, a second trigger blocks TRUNCATE because row triggers do not fire for it)
- [x] Constraint trigger that requires the entries of each transaction to add up to zero (`V15__require_balanced_ledger`, deferred to COMMIT so both rows of a pair can be inserted first, error code `LG002`, index `idx_ledger_entries_transaction_id` on `(tenant_id, transaction_id)`)
- [x] Test that update, delete and an unbalanced insert fail, and a balanced pair is accepted (`LedgerConstraintsTest`, 11 tests on a throwaway `postgres:16-alpine` container: balanced pair and a three-row transaction accepted, a lone row and an unbalanced pair rejected at commit with `LG002` and nothing saved, update, delete and truncate rejected with `LG001`, unknown tenant rejected with 23503, missing account or amount with 23502)
- [x] Update this file with what was built and any decisions (Phase 6 built: `outbox_events` and `ledger_entries` in V11 to V15, all rules enforced by the database and covered by tests; 52 tests pass in total; decisions are listed under Decisions)

## Phase 7: Entities, repositories and seed data
The app starts reading and writing the tables from Java. Flyway still owns the schema, so Hibernate only checks that the entities match it. The seed is fake demo data and loads only when asked.
- [x] Add Spring Data JPA with Hibernate set to `validate`, so it never changes the schema (`spring-boot-starter-data-jpa` replaces `spring-boot-starter-jdbc`, `ddl-auto: validate`, `open-in-view: false` so a web request does not hold a connection from the small pool)
- [x] Entities for `tenants`, `users`, `events` and `seats` (`Seat` keeps its `version` for optimistic locking) (one package per feature, foreign keys as plain UUID ids, roles and statuses as enums stored as text, `text` and `timestamptz` columns marked explicitly so validation matches, `@Version` on `Seat`)
- [x] Entities for `seat_holds`, `orders` and `waitlist_entries` (`Order` has the entity name `TicketOrder` because ORDER is a keyword in JPA queries; new rows start as ACTIVE, PENDING and WAITING like the database defaults)
- [x] Entities for `outbox_events` (`payload` as `jsonb`) and `ledger_entries` (insert-only, the database blocks changes) (payload is raw JSON text cast with `?::jsonb` on write; `LedgerEntry` is `@Immutable` so Hibernate never sends updates)
- [x] Repositories with only the lookups the next phases need (seats by event, the active hold on a seat, pending outbox events) (9 repositories with derived queries only; lookups reachable from the API include the tenant id; `LedgerEntryRepository` extends the base `Repository`, so it has no update or delete methods)
- [x] Repository tests with Testcontainers: real saves and queries on the migrated database (`RepositoriesTest`, 16 tests with `@DataJpaTest` on a throwaway `postgres:16-alpine` container: tenant scoping, ordering, counts, expired holds, the jsonb payload round trip and invalid JSON, and ledger pairs committed for real so a balanced pair is saved and an unbalanced pair fails with `LG002`)
- [x] Demo seed data (fake tenants, buyers, events and seats) that loads only with a `demo` profile (`DemoSeedRunner`: 2 tenants, each with 1 admin, 3 buyers, 1 DRAFT event and 10 seats, A1 to A5 at 5000 and B1 to B5 at 3000 cents; skips a tenant whose slug already exists; all emails use `example.com`)
- [x] Test that the seed loads and respects the database rules (`DemoSeedTest`, 6 tests: tenants, users, events, seats and prices as expected, running again adds nothing, and the seed is not created without the `demo` profile)
- [x] Update this file with what was built and any decisions (Phase 7 built: JPA setup, 9 entities, 9 repositories and the demo seed; 74 tests pass in total; decisions are listed under Decisions)

## Phase 8: Response format, errors, correlation and trace IDs
Every response gets one shape and every request gets ids that can be traced, before the first real endpoints arrive in Phases 9 and 10. Tests use MockMvc with a small test-only endpoint and need no database.
- [x] Response envelope: `{ "success": true, "data": ..., "trace_id": ... }` and `{ "success": false, "error": { "code", "message" }, "trace_id": ... }` (`ApiResponse` and `ApiError` records in the `api` package, null fields left out so a success has no `error` and a failure has no `data`)
- [x] Error codes with fixed HTTP statuses (VALIDATION_FAILED 400, UNAUTHORIZED 401, FORBIDDEN 403, NOT_FOUND 404, HOLD_ALREADY_EXISTS 409, REQUEST_IN_PROGRESS 409, HOLD_EXPIRED 410, SEATS_SOLD_OUT 422, RATE_LIMITED 429, INTERNAL_ERROR 500) and a global exception handler that turns every error into the envelope (`ErrorCode` with 11 codes including METHOD_NOT_ALLOWED 405, `ApiException` for errors thrown on purpose, `GlobalExceptionHandler` for app errors, validation, unreadable JSON, wrong types, missing parameters and headers, unknown URLs and wrong methods; anything else is INTERNAL_ERROR with a generic message and the details only in the server log)
- [x] Test that validation errors, app errors and unexpected errors all come back in the error format, with no stack trace leaked (`ErrorFormatTest`, 10 tests with `@WebMvcTest` and a test-only controller; a crash returns no message, class name or package to the client)
- [x] Correlation id filter: read `X-Correlation-ID` or generate one, echo it in the response and add it to every log line of the request (`CorrelationIdFilter` runs first; a caller id is kept only if it is at most 64 letters, digits, dots, dashes or underscores, otherwise a UUID is generated; removed from the logging context when the request ends)
- [x] Accept a valid W3C `traceparent` header or create a new one, return it, and use its trace id as `trace_id` in the body (`TraceparentFilter` runs second; a valid header keeps the caller's trace id and flags with a new parent id, a missing or invalid one starts a new sampled trace; log lines show `[correlation id trace id]`)
- [x] Test that the correlation id and `traceparent` are echoed and `trace_id` matches (`RequestIdsTest`, 17 test runs: new, echoed and replaced correlation ids, new and continued traces, six kinds of invalid traceparent, `trace_id` in success and error bodies, and ids cleared from the logging context)
- [x] Update this file with what was built and any decisions (Phase 8 built: response envelope, error codes and handler, correlation id and traceparent filters; 101 tests pass in total; decisions are listed under Decisions)

## Phase 9: Authentication and roles
Users can log in and get a signed token, and every request after that is tied to one user and one tenant. Two branches: login first, then the filter and role checks. Tests use fake users only.
- [x] Migration `V16` adds `password_hash` to `users` (new migration, applied ones are never edited) (`V16__add_password_hash_to_users`, nullable so existing rows stay valid)
- [x] Add Spring Security and BCrypt password hashing, with the JWT signing secret and token lifetime read from `.env` and config (`SecurityConfig` has a BCrypt `PasswordEncoder`; `JwtProperties` reads `JWT_SECRET` and `JWT_TTL_MINUTES`, and the app does not start with a secret shorter than 32 bytes)
- [x] `POST /auth/login` with email and password returns a signed JWT with the user id, tenant id and role as claims (1 hour lifetime, no refresh tokens) (`AuthController`, `AuthService` and `TokenService` in HS256; a blank email or password is `VALIDATION_FAILED`)
- [x] Demo seed gives the fake users a hashed password (`DemoSeedRunner` stores a BCrypt hash of the fake password `demo-password` for every demo user; `DemoSeedTest` now has 7 tests)
- [x] Test that a wrong password and an unknown email are both rejected with the same 401 `UNAUTHORIZED` error (`LoginTest`, 7 tests: also a user with no password, an email shared by two tenants, missing fields, and the claims of a good token)
- [x] JWT filter reads `Authorization: Bearer`, checks the signature and expiry, and sets the logged-in user; a missing or bad token gets 401 in the error format (Spring Security's resource-server filter, not a custom one; only `POST /auth/login` and `/actuator/health` are open; `JwtAuthTest`, 6 tests: good, missing, broken, expired and wrongly signed tokens)
- [x] Resolve the tenant from the token only, never from a header or the request body (controllers take a `CurrentUser` parameter, filled by `CurrentUserResolver` from the verified token; `CurrentUserTest`, 3 tests)
- [x] Restrict admin routes to `ADMIN` (403 `FORBIDDEN` for others) with one small admin-only test route, since the real admin endpoints come in Phase 10; login and the health check stay open (`/admin/**` needs the `ADMIN` role from the token; the test route is `GET /admin/ping`)
- [x] Test that a `BUYER` cannot call an admin route and an `ADMIN` can (`AdminRouteTest`, 3 tests: `ADMIN` gets through, `BUYER` gets 403, no token gets 401)
- [x] Update this file with what was built and any decisions (Phase 9 built: password login, signed tokens, tenant and role taken from the token, admin-only routes; 121 tests pass in total; decisions are listed under Decisions)

## Phase 10: Catalog endpoints, validation, pagination, OpenAPI
Admins create events and seats, and logged-in users read them. Every query filters by the tenant from the token. Two branches: the catalog endpoints first, then the API docs. The `v0.1.0` tag comes after this phase.
- [x] Create and read events: `POST /admin/events`, `GET /events` and `GET /events/{id}`; buyers do not see DRAFT events, admins see all; the demo seed gets one ON_SALE event per tenant (`EventController` and `EventService`; a draft or another tenant's event is `NOT_FOUND`)
- [x] Add and list seats: `POST /admin/events/{id}/seats` and `GET /events/{id}/seats`, with the same visibility rule as events (`SeatService` loads the event through `EventService`, so the rule is written once; a repeated label is rejected)
- [x] Input validation, such as no blank name and no negative price, with errors in the existing response format (`spring-boot-starter-validation`; names and venues up to 200 characters, labels up to 20, `starts_at` in the future; errors name the field as in JSON)
- [x] Pagination and sorting on the lists, with a limit on the page size (`PageQuery` and `PageResponse`; default 20, at most 100; events sort by `starts_at` or `name`, seats by `label` or `price_cents`)
- [x] Test the catalog endpoints, including that one tenant cannot see another tenant's data (`CatalogTest`, 11 tests through security, validation and a throwaway `postgres:16-alpine` database)
- [x] OpenAPI and Swagger UI (`springdoc-openapi` 3.2.0; `/swagger-ui.html` and `/v3/api-docs`, with an Authorize button for the token)
- [x] Describe the endpoints and error codes (summaries and groups on the endpoints, error responses added by `OpenApiErrorResponses`, an error code table in the README; `OpenApiTest`, 5 tests)
- [x] Update this file with what was built and any decisions (Phase 10 built: event and seat endpoints with validation and pagination, and the API description; 138 tests pass in total; decisions are listed under Decisions)

## Phase 11: Redis basics and stock seeding
The first part of the leasing core. Redis gets a copy of the free seats, so the next phase can check and take one in a single step. PostgreSQL stays the durable record. Nobody can hold a seat yet.
- [x] Name the Redis keys for the free seats of an event, including the tenant and the event (`FreeSeatKeys`: `allocata:tenant:<tenantId>:event:<eventId>:free_seats`, one set per event)
- [x] When the app starts, load the ids of the AVAILABLE seats of ON_SALE events into Redis (`FreeSeatLoader` replaces each set in one Redis transaction; it runs after the demo seed)
- [x] Test with a throwaway Redis container that Redis matches the database, that loading twice changes nothing, and that DRAFT events are not loaded (`FreeSeatLoaderTest`, 5 tests on `redis:7-alpine` and `postgres:16-alpine`: exact seat ids, HELD and SOLD left out, separate keys per tenant, leftover ids and empty sets removed)
- [x] Update this file with what was built and any decisions (Phase 11 built: the free seats of on-sale events are copied into Redis at startup; 143 tests pass in total; decisions are listed under Decisions)

## Phase 12: Lua claim script
Taking a seat becomes one uninterruptible step inside Redis, so two buyers cannot get the same seat. The script works on the sets from Phase 11. No endpoint yet; the endpoint comes in Phase 13.
- [x] The claim script: return 1 when the seat is claimed, -1 when it is not free, -2 when the buyer already holds a seat for the event; plus the key name of the set of buyers who hold a seat (`HoldKeys`: `allocata:tenant:<tenantId>:event:<eventId>:holders`; `scripts/claim_seat.lua` checks buyer first (`-2`), removes the seat with `SREM` (`-1` if missing), and records the buyer (`1`))
- [x] Load and call the script from Java, with a small result type instead of raw numbers (`SeatClaimer` loads `scripts/claim_seat.lua` once with `DefaultRedisScript<Long>`, runs it via `StringRedisTemplate`, and returns `SeatClaimResult`: `CLAIMED`, `SEAT_NOT_FREE`, or `ALREADY_HOLDING`, throwing `IllegalStateException` on any unexpected reply)
- [x] Test the three results on a throwaway Redis container, and that of many buyers racing for one seat exactly one wins (`SeatClaimerTest`, 5 tests on `redis:7-alpine` and `postgres:16-alpine`: claimed seat leaves free set and adds buyer, second buyer gets `SEAT_NOT_FREE`, same buyer on second seat gets `ALREADY_HOLDING` leaving free set unchanged, unknown seat gets `SEAT_NOT_FREE`, and 50 concurrent threads on one seat produce exactly 1 `CLAIMED`)
- [x] Update this file with what was built and any decisions (Phase 12 built: atomic Lua claim script and Java caller; 148 tests pass in total; decisions are listed under Decisions)

## Phase 13: Hold service and endpoint
A buyer can hold a seat through the API for the first time. Redis decides who gets the seat, and PostgreSQL saves the hold as the durable record. Holds do not expire yet (Phase 16).
- [x] Release a claim in Redis: put the seat back in the free set and remove the buyer from the holders, in one step (`scripts/release_seat.lua` and `SeatClaimer.release`; releasing twice changes nothing)
- [x] Hold service: claim in Redis, save a 10-minute hold and mark the seat HELD in one database transaction, and release the claim if saving fails (`HoldService` starts the transaction with `TransactionTemplate`, so a failure at commit also releases the claim)
- [x] `POST /events/{eventId}/holds` for buyers only: 201 with the hold id and expiry; a taken seat is SEATS_SOLD_OUT (422), a second hold is HOLD_ALREADY_EXISTS (409), a DRAFT or another tenant's event is NOT_FOUND (`HoldController`; the body is `{"seat_id": ...}`, admins get 403)
- [x] At startup, rebuild both the free seats and the holders from the database (`FreeSeatLoader` fills the holders from the ACTIVE holds of each on-sale event)
- [x] Test the endpoint, including a failed save and many buyers asking for one seat (`HoldEndpointTest`, 8 tests on throwaway `postgres:16-alpine` and `redis:7-alpine` containers; with 20 buyers on one seat exactly one gets 201)
- [x] Update this file with what was built and any decisions (Phase 13 built: buyers can hold a seat through the API; 159 tests pass in total; decisions are listed under Decisions)

## Phase 14: Concurrency tests
Prove that holding seats stays correct when many buyers ask at the same moment. These are tests only, unless one finds a bug. Speed is measured later (Phase 20).
- [x] Shared setup for the race tests, and 1000 buyers on 5 free seats: exactly 5 holds, everyone else is told the seat is taken (`HoldRaceTest` on throwaway `postgres:16-alpine` and `redis:7-alpine` containers; each buyer runs on a virtual thread and all start at one gate; 5 holds and 995 `SEATS_SOLD_OUT`)
- [x] One buyer asking for many seats at once gets exactly one hold (50 requests for 50 free seats: 1 hold and 49 `HOLD_ALREADY_EXISTS`)
- [x] Many buyers on random seats: never more holds than seats, no seat held twice, and Redis and the database agree (100 buyers send 500 requests for 20 seats, picked with a fixed seed)
- [x] Test that the seat `version` stops two updates from overwriting each other (saving an old copy of a seat fails with `OptimisticLockingFailureException`)
- [x] Update this file with what was built and any decisions (Phase 14 done: the race tests passed with no change to the app code; 163 tests pass in total)

## Phase 15: Idempotency key
A request sent twice is done only once. The client sends an `Idempotency-Key` header, and a retry with the same key gets the saved answer. Redis keeps the keys.
- [x] Require the `Idempotency-Key` header on `POST /events/{eventId}/holds`: missing or invalid is VALIDATION_FAILED (`IdempotencyKey`; 1 to 64 letters, digits, dots, dashes or underscores)
- [x] Mark a key as in progress in Redis for 60 seconds; a repeat during that time is REQUEST_IN_PROGRESS (409) (`Idempotency` uses one `SET NX` command; keys belong to one user of one tenant)
- [x] Save the final answer for 24 hours and return it to later repeats; the same key with a different request is rejected (success and client error answers are saved as JSON; a different request is VALIDATION_FAILED)
- [x] Test that three identical requests create one hold and get the same answer (`HoldEndpointTest`, one after another and at the same moment)
- [x] Update this file and the README with what was built and any decisions (Phase 15 built: a repeated hold request runs only once; 170 tests pass in total; decisions are listed under Decisions)

## Phase 16: Hold expiry
A hold that is not bought in time ends, and its seat can be taken again. A sweep job does this every few seconds. PostgreSQL is changed first, then Redis.
- [x] Expire one hold in the database: the hold becomes EXPIRED and its seat AVAILABLE, in one transaction; a hold already ended is left alone (`HoldExpiryService`)
- [x] The sweep job: find ACTIVE holds whose time has passed, expire each one, and give the seat back in Redis; one failure does not stop the rest (`HoldExpirySweeper`, every 5 seconds, set by `allocata.holds.sweep-delay`; a failed Redis release is tried again on the next run)
- [x] Test that an expired hold frees the seat and another buyer can take it, using holds whose time has already passed (`HoldExpiryTest`)
- [x] Fix the startup gap: rebuild Redis before the app accepts requests (`FreeSeatLoader` is a `SmartLifecycle` that runs before the web server; the demo seed runs before it)
- [x] Update this file and the README with what was built and any decisions (Phase 16 built: unpaid holds expire and their seats can be taken again; 178 tests pass in total; decisions are listed under Decisions)

## Phase 17: State machine
Events, seats, holds and orders may change status only in allowed ways. An organizer can put an event on sale and close it through the API.
- [x] Define the allowed status changes in one place and refuse all others: event DRAFT to ON_SALE to CLOSED; seat AVAILABLE to HELD to SOLD, or HELD back to AVAILABLE; hold ACTIVE to EXPIRED, RELEASED or CONVERTED; order PENDING to PAID or CANCELLED. Test every refused change (`StatusRules`; the entities change status only through it; `StatusRulesTest` tries every pair of statuses)
- [x] Add a version to events, so two changes at the same moment cannot both be saved (`V17__add_version_to_events`; `HoldRaceTest` saves from an old copy and is refused)
- [x] Admin endpoint to put an event on sale: its free seats are copied to Redis, and a seat added to an on-sale event goes to Redis too. An event with no seats is refused. If loading Redis fails, asking again loads it (`POST /admin/events/{id}/publish`; `FreeSeats` adds seats to Redis)
- [x] Admin endpoint to close an event: its Redis sets are removed and no new hold is accepted. The event is checked again when a hold is saved, so a hold made while closing is refused (`POST /admin/events/{id}/close`; `EventSaleTest` covers both endpoints)
- [x] Update this file and the README with what was built and any decisions (Phase 17 built: events go from DRAFT to ON_SALE to CLOSED through the API and every status change follows one list of rules; 195 tests pass in total; decisions are listed under Decisions)

## Phase 18: Checkout and release
A buyer turns a hold into an order, or gives the hold back. Paying comes later (Phase 31), so an order stays PENDING and its seat stays held until then. The library plan's return and overdue steps become release, because a ticket is not lent out.
- [x] Checkout: `POST /orders` with the hold id turns the buyer's ACTIVE hold into a PENDING order at the seat price. It needs an `Idempotency-Key`, and asking again for the same hold returns the same order. A hold that is not found or not yours is NOT_FOUND, an ended or overdue hold is HOLD_EXPIRED (410), and an event that is not on sale is refused (`OrderService`, `OrderController`; `CheckoutAndReleaseTest`)
- [x] An expired hold also cancels its PENDING order, in the same transaction: the order becomes CANCELLED and the seat is freed as before (`HoldEnding` holds what expiry and release share)
- [x] Release: `POST /holds/{id}/release` ends the buyer's ACTIVE hold (RELEASED), cancels its PENDING order, frees the seat and gives it back in Redis, the same way expiry does (`HoldReleaseService`)
- [x] Test the whole flow with real PostgreSQL and Redis: hold, checkout, release, an expired hold with an order, and that another buyer can then take the seat (`CheckoutAndReleaseTest`, 10 tests on throwaway `postgres:16-alpine` and `redis:7-alpine` containers)
- [x] Update this file and the README with what was built and any decisions (Phase 18 built: a buyer can check out a hold into an order or release it, and an expired hold cancels its order; 208 tests pass in total; decisions are listed under Decisions)

## Phase 19: Rate limiter
One client cannot flood the app: each IP address may make 100 requests per minute, and the next one is refused with `RATE_LIMITED` (429). Redis keeps the count.
- [x] The counter: a Lua script keeps the times of the last requests of one key in Redis, counts those inside the window and refuses when the limit is reached, in one atomic step (`RateLimiter`, limit and window set in `application.yml`). Test that 100 requests pass and the 101st is refused, that the window slides, and that keys do not affect each other
- [x] The filter: every request is counted by the caller's IP address before login is checked. A refused request gets the usual error format with `RATE_LIMITED` (429) and a `Retry-After` header. `/actuator/health` is not counted. `POST /auth/login` has its own lower limit of 10 per minute per IP, so passwords cannot be tried quickly, and the 11th attempt in a minute is refused. The other tests run with a very high limit, so they never hit it
- [x] If Redis fails, requests go through and the failure is logged. The API description shows 429 on every endpoint
- [x] Update this file and the README with what was built and any decisions (Phase 19 built: each IP address is limited to 100 requests a minute, and 10 login attempts a minute; 219 tests pass in total; decisions are listed under Decisions)

## Phase 20: Speed test with k6
Measure the real app, not only the tests: 1000 different buyers go for 5 seats at the same moment, and we record how it behaves. Only numbers we really measured are written down.
- [x] The benchmark data: a `bench` profile that fills an empty database with one organizer, 1 admin, 1000 fake buyers (`bench-buyer1@example.com` and so on, all with one fake password, hashed once so the start is fast) and one event on sale with 5 seats (`BenchSeedRunner`, like `DemoSeedRunner`). Test that it makes exactly this data
- [x] The k6 script `bench/contention-burst.js`: before the burst it logs in the 1000 buyers and reads the event and its 5 seats. Then 100 virtual users share 1000 requests (one per buyer, 15 seconds at most). Each buyer asks for one of the 5 seats and sends a new `Idempotency-Key`. A 201 and a 422 both count as expected answers. It checks the response body of each answer
- [x] The pass rules as k6 thresholds: exactly 5 answers are 201, exactly 995 are `SEATS_SOLD_OUT` (422), no 500, `http_req_failed` under 1%, and p95 under 150 ms. After the run, check the data too: 5 ACTIVE holds, 5 seats HELD, and no free seat left in Redis. The run needs the rate limits raised (`RATE_LIMIT_REQUESTS` and `RATE_LIMIT_LOGIN_REQUESTS`), because all requests come from 127.0.0.1
- [x] Run it for real on a fresh stack and write the results in `docs/benchmarks/` with the date, the machine, the settings and the honest numbers, also if a rule fails. k6 runs from its Docker image, so nothing is installed. A failed rule is looked at in a separate step, not hidden
- [x] Find out why the hold requests are slow. The first run was correct (5 holds, 995 `SEATS_SOLD_OUT`) but p95 was 1.56 s against the 150 ms rule. Change one setting at a time and run the same test again on a fresh stack, starting with the database pool, which is 5 connections (`maximum-pool-size` in `application.yml`). Keep the first result as the "before" and write each new run next to it in `docs/benchmarks/`, with the one change made and the honest numbers. A change that helps becomes its own commit with its reason. If the rule is still missed after a few tries, write down the best result and why it is not reached, and do not change the rule
- [x] Step 5c, decide in Redis first: so far the pool of 20 gives p95 of about 500 ms (two runs), and the 150 ms rule is still failed. Every hold request, even the 995 that lose, reads the event and the seat from the database before Redis decides. Move the Redis claim to the start of `HoldService.hold`. Only a claimed seat goes on to the database transaction, which already checks the event and the seat again. This is safe because the Redis keys hold the tenant and event ids, so only real free seats of an on-sale event of that tenant can be claimed. The price is a change in what a refused hold says: a draft event, another tenant's event, an unknown seat and a closed event all answer `SEATS_SOLD_OUT` and no longer `NOT_FOUND`, with one plain message. Update the tests that expect the old answers, and add a test that another tenant's buyer cannot take a seat (`HoldEndpointTest`, `EventSaleTest`)
- [x] Step 5d, measure it: run the same test again on a fresh stack with the new code, and write the run next to the earlier ones in `docs/benchmarks/` with the honest numbers. This is the last tuning try. If p95 is still above 150 ms, write down the best result and why the rule is not reached on this machine, and do not change the rule
- [x] Update this file and the README with what was built and any decisions (Phase 20 built: the `bench` data, the k6 burst with its pass rules, and four real runs recorded in `docs/benchmarks/contention-burst.md`; every run was correct, and the best p95 is 377.87 ms against the 150 ms rule, which is not reached; 225 tests pass in total; decisions are listed under Decisions). The tag `v0.2.0` is proposed, not made

## Phase 21: Writing events to the outbox
Today a change is saved and nothing else knows about it. A crash between saving and telling someone (an email, the waitlist) would lose the news. The fix: write an event row into `outbox_events` in the same database transaction as the change, so both are saved or neither is. Phase 22 reads the rows and sends them; here we only write them. Events carry ids and times, no names, emails or other personal data.
- [x] The writer: a small service that saves one event (type, tenant, the id of the thing it is about, a JSON payload built from a map) and must run inside a transaction that is already open, so it cannot be used by accident outside one (`OutboxWriter`, `OutboxEventTypes`: `HOLD_CREATED`, `HOLD_EXPIRED`, `HOLD_RELEASED`, `ORDER_CREATED`, `ORDER_CANCELLED`). Test on a throwaway `postgres:16-alpine` container that the row is saved as PENDING with valid JSON, that calling it outside a transaction is refused, and that a rolled back transaction leaves no event (`OutboxWriterTest`)
- [x] A hold writes `HOLD_CREATED` (hold, seat, event, buyer and the time it ends) in the transaction that saves the hold. Test that one hold gives one event, that a refused or failed hold gives none, and that a repeated request with the same `Idempotency-Key` gives no second event
- [x] Ending a hold writes `HOLD_EXPIRED` or `HOLD_RELEASED`, and `ORDER_CANCELLED` when it cancels a PENDING order, in the same transaction as the change (`HoldEnding`, which expiry and release share). Test expiry and release, and that releasing twice writes one event
- [x] Checkout writes `ORDER_CREATED` in the transaction that saves the order, which needs a transaction now because the order was saved with one statement. Asking again for the same hold returns the same order and writes no second event. Test it, and test the whole flow (hold, checkout, release) leaves the expected events in order
- [x] Update this file and the README with what was built and any decisions (Phase 21 built: the outbox writer and five events written in the same transaction as their change; 245 tests pass in total; nothing sends the events yet; decisions are listed under Decisions)

## Phase 22: The outbox relay
Today events are saved and they stay PENDING, because nothing sends them. A relay is a background job that takes the PENDING events and sends them, so two relays running together must never send the same event twice. Here the relay only logs what it would send; the real broker comes in Phase 23.
- [x] The claim query: take the oldest PENDING events, up to a limit, and lock them until the transaction ends. A row another transaction already holds is skipped, not waited for (`OutboxEventRepository.claimPending`, using `FOR UPDATE SKIP LOCKED`). Test on a throwaway `postgres:16-alpine` container that the oldest events come first up to the limit, that a second open transaction gets other rows, and that the rows are free again when a transaction ends (`OutboxClaimTest`)
- [x] The publisher: a small interface the relay calls for each event, with a version that only logs the event type and ids, so the real broker can be swapped in later without changing the relay (`OutboxPublisher`, `LoggingOutboxPublisher`). Test that it logs the type and ids and nothing else
- [x] The relay: in one transaction it claims a batch, publishes each event and marks it SENT (`OutboxRelay`). A crash rolls the transaction back and the rows stay PENDING. If a publish fails, `attempts` goes up by one and the row stays PENDING. Test that PENDING becomes SENT, and that a failing publish keeps the row PENDING with one more attempt (`OutboxRelayTest`)
- [x] Run the relay on a schedule like the hold expiry sweep, with the delay and the batch size in settings (`OutboxRelayJob`). Test that the job sends pending events without being called by hand
- [x] Two relays at the same moment never take the same row. Test that every event is published exactly once (`OutboxRelayRaceTest`)
- [x] Update this file and the README with what was built and any decisions (Phase 22 built: a relay that sends the PENDING outbox events in batches, marks them SENT, and runs every 5 seconds; two relays never take the same row; 255 tests pass in total; the publisher only logs, so nothing leaves the app yet; decisions are listed under Decisions)

## Phase 23: RabbitMQ publish and consume
Today the relay only logs the events, so nothing leaves the app. Now the relay publishes each event to RabbitMQ, and a consumer reads it from a queue. The consumer only logs for now; retries and the dead-letter queue come in Phase 24.
- [x] The exchange and the queue: one durable topic exchange `allocata.events` and one durable queue `allocata.events.queue` that gets every event (`RabbitTopologyConfig`). Test on a throwaway `rabbitmq:4-alpine` container that both exist and are bound together (`RabbitTopologyTest`)
- [x] The publisher: it sends the outbox payload as the message body, with the event type as the routing key (`hold.created`) and the event id, type and tenant id as headers, and waits for RabbitMQ to confirm it saved the message. If there is no confirm it throws, so the relay leaves the event PENDING (`RabbitOutboxPublisher`). A setting `allocata.outbox.publisher` picks `rabbit` (the default) or `logging`, so only one publisher is active. Test that a message arrives with the right body, key and headers, and that a failed send throws (`RabbitOutboxPublisherTest`)
- [x] The consumer: it listens on the queue and logs the event type and ids, never the payload (`OutboxEventConsumer`). A message it cannot handle is logged and dropped, not put back again and again, because retries are Phase 24. Test that it receives a message and that a bad message does not come back
- [x] The whole trip: a hold is created, the relay sends its event, and the consumer gets it with the same ids, on Postgres, Redis and RabbitMQ containers. The test settings use the logging publisher, so the older tests need no broker, and this test turns RabbitMQ on (`EventRoundTripTest`)
- [x] Update this file and the README with what was built and any decisions (Phase 23 built: the exchange and the queue, a publisher that sends outbox events to RabbitMQ and waits for its confirm, a consumer that logs them, and a test of the whole trip; 267 tests pass in total; decisions are listed under Decisions)

## Phase 24: Retries, backoff and the dead-letter queue
Today a failed send is tried again every 5 seconds without end, a failed consumer drops the message, and a repeated event is handled twice. Failures should be tried again with growing waits, and an event that can never work should end up where we can read it. Events carry ids and times only, no personal data.
- [x] The dead-letter exchange and queue: a dead-letter exchange `allocata.events.dlx` and a queue `allocata.events.dlq`, and the main queue sends rejected messages there (`RabbitTopologyConfig`). RabbitMQ refuses to change the settings of a queue that exists, so a local RabbitMQ needs the old queue deleted first. Test on a throwaway `rabbitmq:4-alpine` container that a message rejected without being put back ends up in the dead-letter queue (`RabbitTopologyTest`)
- [x] Consumer retries: the consumer hands each event to a small handler, which logs it for now (`OutboxEventHandler`, `LoggingOutboxEventHandler`). A message that fails is tried again up to 5 times, waiting 1, 2, 4 and 8 seconds, set in the listener settings. Test with a handler that fails twice that the message succeeds on the third try, and that a handler that always fails is called exactly 5 times (`ConsumerRetryTest`)
- [x] Poison messages: a message that still fails after the last try, or has no event type, goes to the dead-letter queue with its body and headers, and does not come back. Test that both kinds arrive there and that the main queue is empty (`PoisonMessageTest`)
- [x] The relay backs off: a failed send gets a time for the next try (`next_attempt_at`, migration `V18__add_outbox_next_attempt_at`) that doubles each time, from 5 seconds up to 5 minutes. The claim query skips events that are not due, and after 5 attempts the event becomes `FAILED` and is not tried again. Test that a failing event waits, is tried again when due, and ends `FAILED`, and that the others still go (`OutboxRelayBackoffTest`)
- [x] Duplicate safe consumers: a table remembers which events a consumer has handled (`processed_events`, migration `V19__create_processed_events`), and the consumer skips an event it has seen. Test that the same event sent twice is handled once (`DuplicateEventTest`)
- [x] Update this file and the README with what was built and any decisions (Phase 24 built: a dead-letter exchange and queue, consumer retries with exponential backoff, poison messages sent to the dead-letter queue, a relay that backs off and gives up after five tries, and consumers that skip events they already handled; 284 tests pass in total; decisions are listed under Decisions). The tag `v0.3.0` is proposed, not made

## Phase 25: Waitlist join
Today a buyer who asks for a seat of a sold out event is only told `SEATS_SOLD_OUT`. Now they can join a waiting line for the event and be told their place in it. Nobody is promoted yet; that comes in Phase 26. The line is first come, first served.
- [x] Joining: a logged-in buyer can join the waitlist of an event only when it has no free seat (it is on sale and no seat has the status AVAILABLE). If a seat is free the request is refused with a new error code, so the buyer holds the seat instead. Joining twice returns the same entry and the same place, and writes no second row (`WaitlistService`). Test that a buyer joins a sold out event, is refused when a seat is free, joins once when asking twice, and cannot join an event of another tenant (`WaitlistServiceTest`)
- [x] The join endpoint: `POST /events/{eventId}/waitlist` answers 201 with the place for a new entry and 200 for an entry that already exists. It is for buyers and is shown in the API description. Test the answers, the roles and the tenant rule (`WaitlistEndpointTest`)
- [x] The place endpoint: `GET /events/{eventId}/waitlist/me` returns the buyer's place, or 404 when they are not on the list. Only people who are still WAITING count in the line. Test it, including that a promoted or cancelled entry is not in the line
- [x] First come, first served: many buyers join one after another and get the places 1, 2, 3 and so on, with no gaps and no repeats, also when some join at the same moment (`WaitlistFifoTest`)
- [x] Update this file and the README with what was built and any decisions (Phase 25 built: a buyer joins the waitlist of a sold out event and sees their place in the line, first come, first served; 306 tests pass in total; decisions are listed under Decisions)

## Phase 26: Promoting the first buyer in line
Today buyers can join the waitlist, but nobody ever leaves it. Now, when a hold ends and its seat is free again, the buyer who has waited longest is promoted. The seat is not kept for them yet; that comes in Phase 27. The line stays first come, first served.
- [x] Promoting one buyer: the oldest WAITING entry of an event becomes PROMOTED, and an outbox event `WAITLIST_PROMOTED` with ids only is written in the same transaction. The entry is taken with `FOR UPDATE SKIP LOCKED`, so two promotions at the same moment never take the same buyer. An empty line does nothing (`WaitlistPromotionService`). Test that the first in line is promoted, that the order is kept, that an empty line is fine, that the outbox event is written, and that two promotions at the same moment promote two different buyers (`WaitlistPromotionTest`)
- [x] Promoting from events: when `HOLD_EXPIRED` or `HOLD_RELEASED` arrives from the queue, one buyer is promoted for that event (`WaitlistPromotionHandler`). `ORDER_CANCELLED` is ignored, because the same ending already sends a hold event and a seat would promote two buyers. A small router passes each event to the logging handler and to this one, each wrapped so that a repeated event is skipped. Test that an ended hold promotes one buyer, that the same event twice promotes once, and that other event types change nothing (`WaitlistPromotionHandlerTest`)
- [x] Showing the promotion: `GET /events/{eventId}/waitlist/me` answers 200 with the status PROMOTED and no place for a promoted buyer, so they can see the good news. A buyer who never joined or was cancelled is still 404. This changes the Phase 25 rule that a promoted buyer gets 404. Test the promoted, cancelled and never joined cases (`WaitlistEndpointTest`)
- [x] The whole trip: a hold is released, the relay sends the event, the consumer receives it, and the first buyer in line is PROMOTED, on Postgres, Redis and RabbitMQ containers (`WaitlistPromotionRoundTripTest`)
- [x] Update this file and the README with what was built and any decisions (Phase 26 built: when a hold ends, the buyer who waited longest is promoted, through the outbox, RabbitMQ and the consumer, and sees PROMOTED on the place endpoint; 322 tests pass in total; decisions are listed under Decisions)

## Phase 27: The claim window
Today a promoted buyer only gets a status, and anyone can still take the free seat. Now the freed seat is held for the promoted buyer for a time, the claim window, and if they do not take it the seat passes to the next buyer in line. The window is a setting, 48 hours by default and a few seconds in tests. It reuses the seat hold and its expiry, so there is no delayed message in RabbitMQ.
- [x] Holding the seat for the promoted buyer: when a hold ends, `WaitlistPromotionHandler` takes the freed `seat_id` from the event and creates a hold on it for the promoted buyer that lasts the claim window (`allocata.waitlist.claim-window`). `HoldService` gets a way to hold for a given length. The `WAITLIST_PROMOTED` event also carries `seat_id`, `hold_id` and `expires_at`. If someone else has already taken the seat, nobody is promoted and the line stays as it is. Test that the promoted buyer holds the seat until the end of the window and that a taken seat promotes nobody (`WaitlistClaimWindowTest`)
- [x] Showing the hold: `GET /events/{eventId}/waitlist/me` shows `hold_id` and `expires_at` for a PROMOTED buyer, so they can check out with the existing `POST /orders`. Test it (`WaitlistEndpointTest`)
- [x] Passing it on: when the hold of a promoted buyer ends, by expiring or by being released, their entry becomes EXPIRED (migration `V20`) and the seat goes to the next buyer. Test with a short window that buyers 1, 2 and 3 are promoted one after another and that an EXPIRED buyer is not in the line (`WaitlistCascadeTest`)
- [x] The whole trip with a short window: a promoted buyer lets the window pass, the next buyer is promoted and holds the seat, on Postgres, Redis and RabbitMQ containers (`WaitlistClaimRoundTripTest`)
- [x] Update this file and the README with what was built and any decisions (Phase 27 built: the freed seat is held for the promoted buyer for a claim window, the buyer sees the hold, and a buyer who lets the window pass becomes EXPIRED so the seat goes to the next one; 334 tests pass in total; decisions are listed under Decisions)

## Phase 28: A circuit breaker
Today nothing protects us from a service that is down. If an email or SMS provider stops answering, every call waits for it and the whole app can freeze. A circuit breaker stops calling a service that keeps failing, answers at once instead, and tries again carefully later. It is written by hand, with no library. The notification worker of the next phase will use it. The numbers are: it opens when more than 50% of the last 20 calls failed, it stays open for a 30 second cooldown, and then it lets one canary call through.
- [x] States and a closed breaker: `BreakerState` (CLOSED, OPEN, HALF_OPEN) and `CircuitBreaker.call`. While closed, a call goes through and its result is recorded in `CallWindow`, which keeps only the last 20 outcomes. A failure is rethrown to the caller and counted. Test that a call returns its result, that a failure is rethrown and counted, and that the window keeps only the last 20 (`CircuitBreakerTest`)
- [x] Tripping: with 20 samples and more than 50% failed, the breaker becomes OPEN. While open, a call fails fast with `CircuitOpenException` and the real call is not made. Test that 11 failures out of 20 trip it, that exactly 10 do not, and that fewer than 20 samples never trip it (`CircuitBreakerTest`)
- [x] Cooldown and canary: after 30 seconds the breaker is HALF_OPEN and lets one canary call through. A success closes it with a fresh window, and a failure opens it again with a new cooldown. The clock is injected, so tests move time instead of waiting. Test that it is still open at 29 seconds, that the canary goes through at 30, and that a success closes it and a failure reopens it (`CircuitBreakerRecoveryTest`)
- [x] One canary at a time: when many calls arrive together while the breaker is HALF_OPEN, only one is the canary and the rest fail fast, and the state changes are thread safe. Test that 32 threads at the same moment call the provider once and that 31 fail fast (`CircuitBreakerRaceTest`)
- [x] Settings and logging: `allocata.breaker.*` for the failure rate, the window size and the cooldown, and a factory that makes named breakers for later phases. Each state change is logged with the name and the counts, never any data. Test that the settings apply and that the state changes are logged (`CircuitBreakerSettingsTest`)
- [x] Update this file and the README with what was built and any decisions (Phase 28 built: a hand written circuit breaker that opens when more than half of the last 20 calls failed, refuses calls for a cooldown and then tests with one canary call, with settings, a factory for named breakers and a log line at each change of state; 359 tests pass in total; decisions are listed under Decisions)

## Phase 29: A notification worker
Today a buyer who is promoted from the waitlist is never told. The seat is held for them, but nobody sends a message. Now a worker sends a message through a fake provider, which we write ourselves: no real email or SMS service, no account. The provider can be switched to "down", and the calls to it go through the circuit breaker of the last phase. Only the `WAITLIST_PROMOTED` event sends a message for now. A message that cannot be sent makes the handler throw, so the retries and the dead-letter queue we already have take over, and no second retry queue is built. The email address is looked up from the buyer in the database, and the address and the text are never written to the log.
- [x] The message and the fake provider: `Notification` (recipient, subject, text), `NotificationProvider`, `FakeNotificationProvider` and `NotificationException`. The fake keeps the last 100 messages it sent and can be switched to down. Test that a sent message is recorded, that a provider set to down throws, and that only the last 100 are kept (`FakeNotificationProviderTest`)
- [x] Send through the breaker: `NotificationSender` calls the provider inside `CircuitBreakerFactory.named("notification")`. Test that the provider is called while it works, and that after 20 failed sends the breaker opens and the provider is no longer called (`NotificationSenderTest`)
- [x] A handler for the promotion event: `NotificationHandler` in the `queue` package, added to `EventHandlingConfig`. It looks up the buyer's email from `buyer_id` and sends one message with the time the hold ends. Test that a promotion sends one message to the buyer, that other events are ignored, that an unknown buyer throws, and that a provider that is down or a breaker that is open also throws so the message is tried again (`NotificationHandlerTest`)
- [x] The whole trip: a buyer is promoted and the message goes through the outbox, RabbitMQ, the retries and the breaker on Postgres, Redis and RabbitMQ containers. Test that a promoted buyer gets exactly one message even when the provider fails the first attempts, and that a provider that stays down sends the event to the dead-letter queue (`NotificationRoundTripTest`)
- [x] Update this file and the README with what was built and any decisions (Phase 29 built: a buyer promoted from the waitlist gets a message through a fake provider, behind the circuit breaker, and a message that cannot be sent goes through the existing retries to the dead-letter queue; 377 tests pass in total; decisions and known gaps are listed under Decisions)

## Phase 30: The ledger core
Today the ledger table and its rules exist, but nothing writes to it. The database already blocks edits and requires every transaction to add up to zero. Now the code that uses it is built: a payment is posted as a pair of entries, a balance is worked out by adding up entries, and a mistake is fixed by a reversal, never by an edit. A payment of 5000 cents puts +5000 on `CASH` and -5000 on `TICKET_REVENUE` in one database transaction. There is no endpoint yet; that is Phase 31. Nothing is linked to an order yet either.
- [x] Post a pair: `LedgerAccount` (`CASH` and `TICKET_REVENUE`) and `LedgerService.post`, which writes a debit and a credit in one database transaction. Test that a post writes two rows with the same transaction id and opposite signs, that an amount of 0 or less is refused, and that two equal accounts are refused (`LedgerServiceTest`)
- [x] Balances by SUM: `LedgerService.balance` adds up the entries of a tenant and an account, with a SUM query in `LedgerEntryRepository` and an index on tenant and account. A balance is never stored. Test that the balance is the sum of the postings, that all accounts of a tenant add up to 0, and that another tenant's entries are not counted (`LedgerBalanceTest`)
- [x] Reversals: a new migration adds `reverses_transaction_id` and a unique index, and `LedgerService.reverse` posts a new transaction with every sign flipped. A transaction can be reversed once, and a reversal cannot be reversed. Test that a reversal flips every row and the balance goes back, that the original rows are untouched, that a second reversal and a reversal of a reversal are refused, even when two arrive at the same moment, and that a transaction of another tenant is not found (`LedgerReversalTest`)
- [x] Always balanced: many postings, part refunds and reversals, some at the same moment. Test that after 50 threads post and reverse, every transaction adds up to 0 and so does every tenant (`LedgerBalancedTest`)
- [x] Update this file and the README with what was built and any decisions (Phase 30 built: a payment is posted to the ledger as a debit and a credit, balances are worked out by adding up entries, a mistake is fixed by a reversal that can be done once, and the ledger stays balanced under many threads; a waitlist ordering bug found on the way is fixed; 401 tests pass in total; decisions are listed under Decisions)

## Phase 31: Charges
Today the ledger can post a payment, but no buyer can pay. An order stays PENDING and its hold runs out. Now a buyer pays their order with `POST /ledger/charges`, and an admin reads the money with `GET /ledger/balance`. The payment is pretend: no card, no provider and no gateway, only the ledger records it. A charge pays the whole price of one order, in one database transaction: the order becomes PAID, the hold CONVERTED, the seat SOLD, the ledger gets `CASH` and `TICKET_REVENUE` entries of the price, and an `ORDER_PAID` event is written. The `Idempotency-Key` is kept in PostgreSQL in a new `charges` table, in the same transaction as the change, so a repeat can never charge twice. This is the fix noted in Phase 15.
- [x] Charge an order: a migration adds the `charges` table (unique order, and unique key per tenant and buyer), and `ChargeService.charge` does the whole change in one transaction while it holds a lock on the hold row, so the expiry sweep and a payment cannot both win. It writes the `ORDER_PAID` event. Test that paying makes the order PAID, the hold CONVERTED and the seat SOLD, with one ledger posting of the price and one event, and that someone else's order is not found, and that an expired hold, a closed event and an order that is not pending are refused with nothing changed (`ChargeServiceTest`)
- [x] Safe repeats: `ChargeService` looks the key up first, and recovers from the database's duplicate error when two requests with one key arrive together. Test that the same key and order returns the same charge, that the same key for another order is refused, and that a new key for an already paid order is refused (`ChargeRepeatTest`)
- [x] The endpoints: `POST /ledger/charges` for a `BUYER`, with the order id in the body and a required `Idempotency-Key`, answering 201 and 200 for a repeat, and `GET /ledger/balance` for an `ADMIN`, with the balance of each account worked out by SUM and a total that must be 0. Test that a buyer pays over HTTP, that the key is required, that a buyer cannot read the balance, and that an admin sees the money (`ChargeEndpointTest`)
- [x] A restart keeps the rule: `FreeSeatLoader` counts CONVERTED holds as holders, as well as ACTIVE ones, so a buyer who paid still cannot hold a second seat of the event after the app restarts. Test that the holders loaded into Redis include a buyer who paid (`FreeSeatLoaderTest`)
- [x] Under load: no new code was planned, but the test found a deadlock between a payment and a release, which is fixed by locking the hold row first (see Decisions). Test that 100 buyers paying at the same moment give a balance equal to the sum of the prices and a ledger that adds up to zero, that 10 requests with one key make one charge, and that a payment and the expiry sweep racing for one hold have exactly one winner and the ledger agrees with the order (`ChargeRaceTest`)
- [x] Update this file and the README with what was built and any decisions (Phase 31 built: a buyer pays an order with `POST /ledger/charges` and an admin reads the money with `GET /ledger/balance`; the payment is pretend and is recorded in the ledger; the idempotency key is kept in PostgreSQL so a repeat never charges twice; a restart keeps the one-seat rule for paid seats; many buyers paying at once, ten requests with one key and a payment racing the end of its hold all end in a consistent state, and the race test found and fixed a deadlock; 428 tests pass in total; decisions and known gaps are listed under Decisions)

## Phase 32: The daily settlement job
Today money comes in and the ledger records it, but nothing runs on its own. The master plan has a daily fines job for late library returns. A ticket is not lent out, so there are no late returns, and the part that stays is the useful one: a job that posts to the ledger once per day and is safe to run twice. Here it posts a platform fee. Each day, for each tenant, the job adds up the charges of every whole day that is over and not yet settled, and posts a fee of a few percent of the sum (a setting, 5 by default) as one ledger posting: a debit on `TICKET_REVENUE` and a credit on a new account `PLATFORM_FEE`, so the total stays 0. A new `settlements` table has one row per tenant and day, in the same database transaction as the posting, and a unique index on tenant and day means two runs can never settle a day twice. Days use UTC, and today is never settled. If the app was down for some days, the next run settles all of them. The fee is the sum times the percent, rounded down, and a fee of 0 makes a row and no posting, because the ledger refuses 0. There are no refunds yet, so a day's sum only goes up.
- [x] Settle one day: a migration adds the `settlements` table (unique tenant and day), `LedgerAccount` gets `PLATFORM_FEE`, and `SettlementService.settle` adds up one tenant's charges for one day, posts the fee and saves the row in one transaction. Test that the sum and the fee are right, that the fee is posted as two ledger rows that add up to 0, that the fee is rounded down, that a fee of 0 makes a row and no posting, and that another tenant's charges are not counted (`SettlementServiceTest`)
- [x] Find the days to settle: a query finds every tenant and past day that has charges and no settlement, and `settleDueDays` settles them. Test that days missed while the app was down are all settled, that today is never settled, and that a day without charges makes no row (`SettlementCatchUpTest`)
- [x] Safe to run twice: the unique index decides when two runs meet, and the loser is rolled back with its ledger rows. Test that a second run changes nothing, and that 10 threads settling the same day make one settlement and one posting, and a ledger that adds up to 0 (`SettlementRaceTest`)
- [x] The job: `SettlementJob` runs on a schedule, with settings `allocata.settlement.delay` (1 hour by default) and `allocata.settlement.fee-percent` (5 by default, checked at startup), and logs counts only. Test that the job is wired and runs, that it logs counts and no data, and that an admin sees `PLATFORM_FEE` in `GET /ledger/balance` after a run (`SettlementJobTest`), and that the settings are read and bad ones are refused (`SettlementSettingsTest`)
- [x] Update this file and the README with what was built and any decisions (Phase 32 built: a job settles every day that is over, for every tenant, and posts a platform fee to the ledger once per tenant and day, also for days missed while the app was down, and it is safe to run twice and in two places at once; a full run found and a follow-up fix closed a race in which the expiry sweep could overwrite a paid hold; 452 tests pass in total; decisions and known gaps are listed under Decisions)

## Phase 33: Reconciliation
Today the ledger cannot be edited and always adds up to zero, but nothing checks that it agrees with what should have caused it. Now a second pair of eyes compares the ledger with the charges, the orders and the settlements of each tenant. It only reports: the ledger is immutable, so a person decides what to do, and a fix is a reversal. The checks are: the ledger total is 0; `CASH` equals the sum of the charges; every charge has its two ledger rows (`CASH` +amount and `TICKET_REVENUE` -amount); `PLATFORM_FEE` equals minus the sum of the settlement fees, and every settlement with a fee has its two rows; every settlement's stored sum equals the charges of its day; every PAID order has exactly one charge of its price, and every charge belongs to a PAID order. The checks of one tenant run in one read-only transaction with the isolation level REPEATABLE READ, so a payment that commits halfway cannot look like a mismatch. A mismatch is logged as a warning with the tenant id, the name of the check and the expected and actual cents, and no personal data. One tenant that fails does not stop the others. Until refunds exist, a reversal of a payment shows up as a mismatch, which is right.
- [x] Check charges against the ledger: `ReconciliationService.check` returns a report with a list of mismatches (the check, the expected and the actual cents) for one tenant, covering the ledger total, the cash balance and the two rows of each charge, read in one consistent snapshot. Test that a clean tenant has no mismatch, and that a charge with a changed amount, a deleted charge and an edited ledger row (made by switching the database triggers off for the test's own connection) are each found (`ReconciliationServiceTest`)
- [x] Check settlements and orders: the revenue and platform fee balances, the two rows of each settlement with a fee, each settlement's stored sum against the charges of its day, and the pairing of PAID orders and charges. Test that each of these is found when the data is tampered with, and that a clean tenant still has no mismatch (`ReconciliationSettlementTest`)
- [x] The job: `ReconciliationJob` checks every tenant on a schedule, with settings `allocata.reconciliation.initial-delay` (1 minute by default) and `allocata.reconciliation.delay` (1 hour by default), checked at startup by `ReconciliationProperties`, and logs each mismatch as a warning and the counts as one summary line. Test that a tampered tenant is logged with its numbers and a clean tenant is not, that one tenant failing does not stop the others, that the log has no names or emails, that bad settings are refused, and that the job runs on its own (`ReconciliationJobTest`)
- [x] The endpoint: `GET /ledger/reconciliation` for an `ADMIN` runs the checks for the admin's own tenant and shows the result. Test that an admin sees a clean result and a tampered one, that another tenant's problems are not shown, and that a buyer is refused (`ReconciliationEndpointTest`)
- [x] Update this file and the README with what was built and any decisions (Phase 33 built: a reconciliation compares the ledger of each tenant with its charges, settlements and PAID orders, in one consistent snapshot, and only reports; a job runs it every hour and logs each difference as a warning, and an admin can run it for their own tenant with `GET /ledger/reconciliation`; 478 tests pass in total; decisions and known gaps are listed under Decisions)

## Phase 34: Structured logs
Today a request gets a correlation id and a trace id, and the log pattern prints them as `[id id]`, but the outbox row does not keep them. The relay and the consumer run on other threads, long after the request, so their log lines show `[ ]` and the id is lost where it matters most. Scheduled jobs log without an id too. Now the logs become JSON, one object per line, with the ids as fields, and the ids travel with the event: the outbox row keeps them, the relay sends them as message headers, and the consumer puts them back in the logging context while it handles the message, so one request can be followed through the app, the queue and the worker. JSON comes from the structured logging that Spring Boot already has, so there is no new dependency, and a setting switches back to plain text for reading logs on a laptop. Each scheduled run gets a run id of its own, so its lines can be grouped. Only ids go into the logging context, never an email or a name, and an id from a message header is used only if it passes the same safe-id rule as the request filter, so a message cannot fake log lines.
- [x] JSON logs: `logging.structured.format.console` is set to the JSON format, with a setting `LOG_FORMAT` to go back to plain text, and the old `logging.pattern.level` is used only for plain text. Test that every console line is valid JSON with a time, a level and a message, that the correlation id and trace id of a request are fields of its lines, and that no line has an email (`StructuredLogTest`)
- [x] Ids outside a request: a small `LogContext` helper sets an id in the logging context and removes it again, and each scheduled run (settlement, reconciliation, expiry sweep, outbox relay) gets a run id. Test that the lines of a run carry its id and that the id is gone after the run (`LogContextTest`)
- [x] The outbox keeps the ids: a migration adds the nullable columns `correlation_id` and `trace_id` to `outbox_events`, and `OutboxWriter` copies them from the logging context, in the same transaction as the change. Old rows and events written outside a request have none. Test that an event written during a request has that request's ids and one written outside a request has none (`OutboxCorrelationTest`)
- [x] The relay sends them: `RabbitOutboxPublisher` adds the ids as message headers next to the event type, tenant id and event id. Test that a published message has the headers, and that a row without ids sends none (`RabbitOutboxPublisherTest`)
- [x] The consumer restores them: `OutboxEventConsumer` puts the ids from the headers into the logging context while it handles a message and always removes them afterwards, because threads are reused, and it ignores a header that is not a safe id. Check that a retried message keeps its headers, and if it does not, copy them in the retry step. Test the whole path: a request, the outbox, the relay, RabbitMQ and the consumer, where the consumer's log line has the correlation id that the response header gave, and that an unsafe header is ignored (`CorrelationAcrossQueueTest`, `ConsumerRetryTest`)
- [x] Update this file and the README with what was built and any decisions (Phase 34 built: JSON logs, run ids for scheduled jobs, and the correlation id and trace id carried through the outbox and RabbitMQ to the consumer; 504 tests pass in total; decisions are listed under Decisions)

## Phase 35: Live events (SSE)
Today the only way to see what the app is doing is to read its logs. Now an admin can open one connection to `GET /telemetry/events` and see the events of their own tenant as they happen, over SSE (Server-Sent Events), one long HTTP response that the server keeps writing to. The events come from RabbitMQ into a small event bus in the app. The stream gets its own temporary queue, so every instance of the app receives a copy and the work queue is not touched. A message on the stream has only the event type, the event id, the time and the correlation id, never a payload, a name, an email or a user id. A caller can choose their own correlation id, so it is shown only if it passes the safe-id rule. There is no replay: events sent while nobody is connected are not shown later, although they are still in the outbox table. The browser's `EventSource` cannot send the `Authorization` header, so the dashboard of Phase 36 will read the stream another way, and the token is never put in the URL.
- [x] Event bus: `TelemetryBus` keeps the listeners of each tenant in memory and gives each a `TelemetryEvent`, and a listener that fails does not stop the others. Test that a listener gets only the events of its own tenant and that a removed listener gets nothing (`TelemetryBusTest`)
- [x] The endpoint: `TelemetryController` serves `GET /telemetry/events` as `text/event-stream`, for the `ADMIN` role, with the tenant taken from the token. Test that an admin receives an event put on the bus, that a buyer gets 403 and a caller without a token 401, and that another tenant's events do not arrive (`TelemetryEndpointTest`)
- [x] Feed the bus from RabbitMQ: `TelemetryListener` reads a temporary queue of its own, bound to the events exchange, and puts each event on the bus. Test that a published event reaches the bus, that the work queue still gets it, and that the message has no payload (`TelemetryFeedTest`)
- [x] Healthy connections: a heartbeat, removal of a connection that closed or timed out, and a limit on open connections, with settings in `application.yml`. Test that a closed connection is removed and that one connection too many is refused (`TelemetryConnectionTest`)
- [x] The whole path: a real hold request, the outbox, the relay, RabbitMQ and the stream. Test that the admin's stream shows `HOLD_CREATED` with the correlation id of the request (`TelemetryStreamTest`)
- [x] Update this file and the README with what was built and any decisions (Phase 35 built: an event bus, `GET /telemetry/events` fed from RabbitMQ, a heartbeat and a connection limit, and a test of the whole path; 521 tests pass in total; decisions are listed under Decisions)

## Phase 36: Dashboard UI
Today the live stream can only be read with a tool such as `curl`. Now a small web page lets an admin log in and watch the events of their tenant and a few numbers change. It is a Next.js project in a new `ui/` folder, the first frontend of the project. The browser talks only to the Next.js server, and that server calls the app with the admin's token, so the token stays out of the URL and out of page scripts, and the app needs no CORS change. Next.js sends anonymous usage data to its maker unless told not to, so it is turned off, and the page has no analytics or tracking. The versions of Node and Next.js are checked before anything is installed. Only fake data is shown; the `demo` profile already creates fake admins. The counts of the queue and the dead-letter queue are for the whole system, not one tenant: an admin sees only numbers.
- [x] The project and login: a Next.js project in `ui/` with telemetry off, its build output and packages ignored by Git, and a login page whose server side calls `POST /auth/login` and keeps the token in an `HttpOnly` cookie. Check that it builds, that a demo admin can log in and that a wrong password is refused
- [x] Live event list: the page shows the events of `GET /telemetry/events` through the Next.js server, and connects again when the stream ends. Check that a hold shows up on the page
- [x] Seat counters: a new admin endpoint gives the free seats and active holds of the admin's tenant, and the page shows them. Test that the numbers follow a hold and that another tenant's seats are not counted
- [x] Queue counts: a new admin endpoint gives the number of messages in the events queue and in the dead-letter queue, and the page shows them. Test that the numbers follow the queues and that a buyer gets 403
- [x] Update this file and the README with what was built and any decisions (Phase 36 built: a Next.js dashboard with admin login, the live event list, seat counters and queue counts, and two admin endpoints; 525 Java tests pass in total; decisions are listed under Decisions)

## Phase 37: Chaos backend
Today the tests check what happens when one part fails, but nobody can break the running app and watch it recover. Now an admin can switch on a fault, such as a slow or paused consumer, see messages pile up on the dashboard and see them handled when the fault ends. This is called chaos testing. The endpoint exists only when the app is started with the `chaos` profile, so in a normal start it answers 404. Every fault has a time limit and ends by itself. Nothing is deleted and no process is killed: a stopped worker is imitated by stopping it inside the app. A fault affects the whole system, not one tenant, which is acceptable for a test tool that runs on a laptop with fake data. Phase 38 adds the buttons to the dashboard.
- [x] The switch: a fault store and `POST /chaos/fault` to start and end a fault, for the `ADMIN` role and only in the `chaos` profile, with a longest allowed time. Test that a buyer gets 403, that the endpoint is not there without the profile, that a too long time is refused and that a fault ends by itself
- [x] Slow consumer: a fault adds a delay before the consumer handles an event. Test that the event is still handled, only later, and that there is no delay after the fault ends
- [x] Paused workers: a fault stops the outbox relay or the consumer. Test that events wait, in the outbox or in the queue, that none is lost, and that work goes on when the fault ends
- [x] Failing notifications: a fault makes the fake notification provider fail. Test that the circuit breaker opens and that messages are sent again after the fault ends
- [x] Recovery from start to end: real requests while the consumer is paused, then the fault ends. Test that every event is handled once and nothing is in the dead-letter queue
- [x] Update this file and the README with what was built and any decisions (Phase 37 built: a fault switch for admins in the `chaos` profile, four faults and a recovery test from start to end; 542 Java tests passed in the last full run on the author's PC, and the recovery test added after it passed in the run on GitHub; decisions are listed under Decisions)

## Phase 38: Chaos panel
Today a fault can only be switched on with a tool such as `curl`. Now the dashboard gets buttons to break a part of the app, shows which faults are on and for how long, and shows the state of the notification circuit breaker, so an admin can watch the app fail and recover. The browser still talks only to the Next.js server, which adds the admin's token, and a request sent from another site is refused, as at login. Without the `chaos` profile the page says that chaos testing is off. Only fake data is shown. The UI has no automated tests and CI does not build it, so the page steps are checked by hand. Notifications are sent only when a buyer is promoted from a waitlist and the breaker looks at 20 calls, so a demo needs a smaller window to show it opening.
- [x] Breaker state endpoint: an admin can read whether the notification breaker is closed, open or half open. Test that it follows the breaker and that a buyer gets 403
- [x] Chaos buttons: the page starts and stops each of the four faults. Check that each button works, that the page says so when the `chaos` profile is off and that a request from another site is refused
- [x] Active faults: the page shows the faults that are on and the seconds left. Check that a fault disappears when it ends
- [x] Breaker state on the page: the page shows the state and asks again every few seconds. Check that it changes while notifications fail and recovers afterwards
- [x] Update this file and the README with what was built and any decisions (Phase 38 built: a breaker state endpoint, and on the dashboard the chaos buttons, the faults that are on and the breaker state; the Java tests passed in the runs on GitHub; decisions are listed under Decisions)

## Phase 39: Zero-downtime expand/contract migration
Renaming a column in one go breaks the version of the app that is still running during an update. Expand and contract makes the change in small steps, so that each version of the app works with the database next to the version just before it. The example is renaming the column `events.venue` to `venue_name`. The API keeps the field `venue`, so users of the app see no change. Each step is its own PR; on a real system each would be its own release. Everything runs on one laptop, so this shows the pattern and does not prove a release without downtime. The last step deletes the old column after its values are copied; on real data that needs a backup.
- [x] Expand: add the column `venue_name`, empty allowed. The app writes both columns and reads `venue`. Test that an event written the old way still works
- [x] Backfill: copy `venue` into `venue_name` for the rows that have no value. Test that old rows are filled
- [x] Switch reads: the app reads `venue_name` and still writes both. Test that events are read from the new column
- [x] Stop old writes: `venue` may be empty and `venue_name` is required. The app writes only `venue_name`. Test that new events work and that the version before still can
- [x] Contract: drop the column `venue`. Test that events can be created and read
- [x] Update this file and the README with the pattern, what was built and any decisions (Phase 39 built: `events.venue` renamed to `venue_name` with the migrations `V26` to `V29`, the app changed in between; 548 Java tests passed in the last full run on the author's PC; decisions are listed under Decisions)

## Phase 40: Integration tests (skipped)
Skipped on purpose. The phase asked for a container test setup and full flow tests, and the earlier phases already added tests that run on real PostgreSQL, Redis and RabbitMQ containers, including holds, checkout, charges, the ledger and events going through the queue. It was not checked that one single test goes from a hold to a payment and on through the queue. Not solved by skipping: the full test run is slow (22 to 28 minutes on the author's PC in recent runs, with a 30 minute limit in CI), and containers are still started again for many test classes.

## Phase 41: CI (skipped)
Skipped on purpose. The phase asked for a build and test workflow with containers, which earlier phases already added (`.github/workflows/ci.yml`, run on pull requests), and for a status badge in the README, which was left out. Not solved by skipping: CI does not type check or build the dashboard in `ui/`, so that is checked by hand, and the tests run on `main` only when `pom.xml` changes.

## Phase 42: Final benchmark
The speed test was last run before much of the app was built, so its numbers may no longer be true. Run it again on the whole stack and write down what comes out, whether it is better or worse. The rule that must hold is correctness: 1000 buyers go for 5 seats and exactly 5 get one. The speed target (hold p95 under 150 ms) was not reached before and may not be now. The test needs an empty database, so the local fake data is deleted first.
- [x] Run the speed test: empty database, the app with the `bench` profile, k6 with 1000 buyers and 5 seats, then check the database and Redis
- [x] Write the results in `docs/benchmarks` and the README, with the machine and the date, and tick this list (Phase 42 done: exactly 5 of 1000 buyers got a seat; hold p95 was 286.86 ms, so the 150 ms target is still not reached)

## Phase 43: Architecture decision records
The decisions are listed in this file, but not what else could have been chosen or what each choice costs. Write one short record for each of the main choices in `docs/adr/`: the problem, the choice, the other options, and the cost. A record says only what the project really does, and says so where another option was not tried. All five are written in one PR.
- [x] Seat claims with a Redis Lua script instead of database advisory locks
- [x] A transactional outbox instead of change data capture
- [x] A double-entry ledger
- [x] RabbitMQ as the message broker
- [x] A hand-written circuit breaker, and how it closes again
- [x] Link the records from the README and tick this list

## Phase 44: Final README
The README is what a visitor reads first. It has a long status list and no diagram. Make it short and useful, and say only what the project really does. All steps go on one branch, `docs/repo-readme-final`, with one commit for each step and one PR at the end. The commands in the quick start and the API examples are run once before they are written down, with fake users only.
- [x] An architecture diagram: the app, PostgreSQL, Redis, RabbitMQ and the dashboard, and how a hold moves through them
- [x] A shorter quick start
- [x] API examples: log in, hold a seat, check out and pay
- [x] The speed test result, including the missed target, and what to improve next
- [x] Shorten the status list, fix the opening text and tick this list
- [ ] Tag `v1.0.0`

## Decisions
- The repo already existed on GitHub (Strike2Verse/Allocata-Core) with an MIT license.
- Domain: event ticketing. Allocata is the allocation engine, ticketing is its use case.
- The original plan used a library lending example. It is translated to ticketing:
  asset becomes event, item becomes seat, lease becomes a 10-minute seat hold,
  checkout becomes an order, return becomes a cancellation or refund, and the
  fine ledger becomes a payment ledger. Rules with no ticketing equivalent
  (overdue states, the daily fines job) are redesigned when their phase comes.
- Flyway was set up in Phase 2, one phase earlier than planned. Applied migrations
  are never edited; changes go in a new version.
- Tests use the same Postgres image as compose (`postgres:16-alpine`). The Debian-based
  `postgres:16.15` image rejected this machine's `Asia/Calcutta` time zone name.
- Folders, `.editorconfig` and similar files are added only when a phase needs them.
- Local passwords live only in `.env`, which Git ignores. The Postgres and
  RabbitMQ images create their users from it on first start.
- Phase 4 scope: one price per seat (`price_cents`, integer, no floating point money), seat
  `status` lives on `seats` for now, and general admission (tickets without seat numbers)
  is deferred. If Redis becomes the source of truth for holds in Phase 11, the column stays
  as the durable record.
- Phase 5 scope: one hold covers one seat and one order covers one hold, so buying several
  seats means several orders for now. A cart or order with many items is deferred. The waitlist
  is per event, not per seat, like the library waitlist was per title. `seats.status` stays as
  the durable record while `seat_holds` keeps the history of who held what and when.
- Order `status` has no REFUNDED value yet; refunds and the payment ledger arrive in Phase 30.
- The seat count of an event is derived from the `seats` rows, not stored on `events`, so it
  can never drift from the real seats. `tenant_id` is repeated on `seats` so tenant checks
  need no join.
- A seat has at most one ACTIVE hold, enforced by a partial unique index (`uq_seat_holds_active_seat`)
  rather than by app code, so a race between two buyers cannot double-hold a seat. Old holds stay as
  rows, so `seat_holds` is the history of who held what and when.
- The database does not check that `tenant_id` on an order, hold or waitlist entry matches the tenant of
  the seat, event or user it points to. The app must keep them consistent; a database check is deferred.
- Phase 6 scope: the ledger is a ticketing payment ledger from the start (the library plan called it
  `fine_ledger_entries`), used for payments and refunds in Phase 30. Amounts are signed integer cents
  with no floating point money. Mistakes are fixed with a new reversing entry, never an edit. The outbox
  keeps `tenant_id` like every other table.
- The ledger and the outbox only store data and enforce rules. Writing outbox events, relaying them to
  RabbitMQ and posting payments and refunds to the ledger come in later phases. A ledger transaction must be
  inserted as one database transaction, because the balance is checked at COMMIT; a lone row fails.
- `price_cents` and `amount_cents` are integer cents, a unit and not a currency type. No currency is stored
  yet, so the app assumes one currency. A `currency` column or `bigint` amounts can be added in a new
  migration if they are ever needed.
- Phase 7 scope: JPA with Hibernate `ddl-auto: validate`, because Flyway owns the schema. Repositories only
  get the lookups the next phases need. The master plan's library and lab equipment seeds become one
  ticketing demo seed. It loads only with a `demo` profile, so tests and real setups stay clean, and
  every value is fake (for example `buyer1@example.com`).
- Entities use plain UUID ids for foreign keys, not JPA relations, so every query stays visible and nothing
  loads behind the scenes. Relations can be added later where they help.
- `createdAt` is set by each entity constructor; the database default stays as a backup for rows written by SQL.
- Demo events stay DRAFT until event status changes exist (the state machine phase).
- Optimistic locking on seats is mapped (`@Version`) but not tested yet, because nothing changes a seat yet.
  It is tested with the hold logic and the concurrency tests in Phases 13 and 14.
- Repository and seed tests use `@DataJpaTest` with Testcontainers and only need the Docker engine.
  `AllocataCoreApplicationTests` starts the whole app and still needs the compose stack.
- Phase 8 scope: the library error codes are translated to ticketing (INVENTORY_DEPLETED becomes SEATS_SOLD_OUT,
  LEASE_ALREADY_HELD becomes HOLD_ALREADY_EXISTS, LEASE_EXPIRED becomes HOLD_EXPIRED), and NOT_FOUND 404 and
  INTERNAL_ERROR 500 are added. Successful responses use the same envelope as errors. All codes are defined now;
  each is first used in the phase that needs it. Tracing stays two small filters with no new libraries; full
  tracing and JSON logs come in the visibility phase.
- METHOD_NOT_ALLOWED 405 was added beyond the plan, so a wrong method is not reported as a 500. The 422 status
  uses `HttpStatus.UNPROCESSABLE_CONTENT`, Spring 7's name for it.
- Invalid request body fields (Bean Validation) are handled but tested in Phase 10, where the validation
  library is added.
- Request ids are kept in one place (`RequestIds`). Forwarding the trace to outgoing calls is wired when the first
  one exists (RabbitMQ, Phase 23).
- The health endpoint shows details such as the disk path (`show-details: always`). That is fine locally and is
  restricted with the security work in Phase 9.
- Test-only controllers keep full `/test/...` paths on purpose; the editor's common parent path hint is ignored.
- Hold expiry, converting a hold into an order and promoting from the waitlist are not built yet. These
  tables only store the data and enforce the basic rules.
- Phase 9 scope: JWT through Spring Security's built-in resource-server support (Nimbus) instead of a
  separate `jjwt` library, so there is one dependency and it matches what many real teams use. The token
  is signed with an HS256 secret kept in `.env`, never committed. It lives 1 hour and there are no
  refresh tokens yet. An unknown email and a wrong password return the same 401, so the response does
  not reveal which emails exist. The role is BUYER, not MEMBER.
- Login takes only an email and password. The same email can exist in two tenants; such a login is rejected with
  the usual 401 instead of guessing. A tenant slug in the login body can be added if that is ever needed. There is
  no sign-up endpoint; the only users are the ones the demo seed creates.
- The tenant of a request comes only from the token (`CurrentUser`). Every Phase 10 query must filter by it.
- Admin endpoints go under `/admin/`, where one rule protects them all. `GET /admin/ping` can be removed once real
  admin endpoints exist.
- A token cannot be cancelled before it expires, so a role change takes effect at the next login.
- The health endpoint needs no login, so it shows only `UP` or `DOWN` (`show-details: never`). The placeholder
  `JWT_SECRET` in `.env.example` is too short to be accepted, so nobody can run with a secret that is public.
- Phase 10 scope: buyers see only events that are not DRAFT, and admins see all events of their tenant. Status changes
  arrive with the state machine phase, so the demo seed creates one ON_SALE event per tenant next to the DRAFT one.
  This replaces the earlier rule that all demo events stay DRAFT.
- A request body never carries a tenant or a status. The tenant comes from the token, and a new event is DRAFT and a new
  seat is AVAILABLE. Something the caller may not see answers `NOT_FOUND`, not `FORBIDDEN`, so it does not reveal that it exists.
- A repeated seat label is `VALIDATION_FAILED`. The unique constraint decides, so two requests arriving together cannot both win.
- Lists are sorted only by named fields, with `id` as the tie-breaker so no row shows up on two pages. Seat labels sort as
  text, so `A10` comes before `A2`.
- The API description needs no login, so it can be turned off with `API_DOCS_ENABLED=false`. `springdoc-openapi` is pinned
  to 3.2.0, which is built for Spring Boot 4.1; check this when Spring Boot is upgraded.
- The demo seed skips tenants that exist, so a database seeded by an older version keeps its old data. Reset the local
  data with `docker compose down -v` to seed again.
- There is still no sign-up endpoint. `GET /admin/ping` stays for now.
- Phase 11 scope: Redis holds the ids of the free seats of each event, not only a number (the library plan counted copies).
  A buyer picks a specific seat, so Redis must know which seats are free; the number of free seats is the size of the set.
- PostgreSQL is the record of seats and Redis is a copy, rebuilt from it at every start. The app does not start if Redis
  cannot be reached.
- The copy is made only at startup, so a seat added to an on-sale event later is not in Redis until a restart, and the set
  of an event that leaves ON_SALE is not removed. Both still need handling, at the latest when event status changes exist.
- Rebuilding a set would undo claims that are not yet in the database. This is safe now, because nothing claims a seat;
  the claim and hold phases must keep it safe, also with more than one app instance.
- Phase 12 scope: a buyer can hold one seat per event for now, so the script keeps a set of the buyers who hold a seat
  next to the set of free seats. Buying several seats at once is deferred, like the cart in Phase 5.
- A buyer stays in the `holders` set until the expiry phase removes them (Phase 16).
- There is no HTTP endpoint yet; Phase 13 adds `POST` for holds, maps `-1` to `SEATS_SOLD_OUT` (422) and `-2` to
  `HOLD_ALREADY_EXISTS` (409), and writes the hold to PostgreSQL.
- Reloading the Redis sets at startup (`FreeSeatLoader`) would undo claims not yet saved in PostgreSQL, so Phase 13
  must keep Redis and the database consistent.
- Phase 13 scope: only buyers hold seats, so admins get FORBIDDEN. Redis is the fast first check and the unique index on
  active holds is the final one. A taken seat answers SEATS_SOLD_OUT with a message about that seat, not the whole event.
- If the database says a claimed seat is already taken, only the buyer is removed from the holders, so Redis stops
  offering the seat. Any other failure releases the claim.
- One seat per buyer per event is enforced only by Redis; the database does not check it.
- The startup rebuild runs after the app starts accepting requests, so it can miss a hold made while it runs. Fix it
  in Phase 16, and in any case before real users or more than one app instance.
- Holds are saved with an expiry time, but nothing expires them until Phase 16.
- Phase 14 scope: the race tests go through the hold service or endpoint, not only the Redis script, and check the database
  too. The library plan's "stock never goes negative" becomes "never more holds than seats".
- The race tests call `HoldService` directly, not the HTTP endpoint. They prove the holds stay correct, not how fast the
  app is; speed is measured in Phase 20.
- The seat `version` is now tested, which closes the Phase 7 note that it was not.
- Phase 15 scope: only the hold endpoint needs a key for now. The library plan asks for it on every change; admin
  actions can get it later, and login does not need it. The same key with a different request is rejected (not in the
  library plan). Server errors (500) are not saved, so a retry can try again.
- Idempotency is a small service that the hold endpoint calls, not a servlet filter, so the flow is easy to read.
- Error answers such as SEATS_SOLD_OUT are saved too: a key stands for one attempt, and a new attempt needs a new key.
- Limits: a request that runs longer than 60 seconds loses its mark, and if Redis cannot save the answer, a repeat
  runs again. The one-seat-per-buyer rule and the database still stop a second hold.
- Fix for later: when charges arrive (Phase 31), keep the key in PostgreSQL in the same transaction as the change, so a
  repeat can never charge twice. The hold endpoint can move to the same way then. Phase 31 did this for charges; the hold and
  checkout endpoints still use the Redis service.
- Basic CI was added early, before Phase 41: GitHub Actions runs all tests on pull requests to `main` and skips changes
  to Markdown files only. After a merge it runs again only when `pom.xml` changed, so the Maven downloads stay cached.
- Phase 16 scope: expiry only. Checkout (Phase 18) must check `expires_at` itself, because the sweep runs every few
  seconds. Offering a freed seat to the waitlist and publishing an event come in later phases.
- If Redis fails after the database save, the sweep tries the release again on each run. The list is kept in memory,
  because a restart rebuilds Redis from the database anyway. A retry is dropped if the buyer already holds again.
- The startup rebuild is safe for one app instance only. A second instance starting up could undo a claim made through
  the first. Fix it before running more than one.
- Phase 17 scope: the rules cover events, seats, holds and orders. A final status has no way out, so a CLOSED event
  cannot reopen and a SOLD seat stays sold. Cancelling events, refunds and editing an event are not built.
- A refused status change throws `IllegalStateException` in the entity, and the API answers `INVALID_STATE_TRANSITION`
  (409), a code added beyond the first list. A draft with no seats is `VALIDATION_FAILED`.
- This closes the Phase 11 and 13 notes: a seat added to an on-sale event goes to Redis at once, and closing an event
  removes its sets. The startup rebuild remains only as a safety net.
- Publishing again, or closing again, repeats the Redis step. This is how a Redis failure is fixed without a restart.
  `FreeSeats.offer` only adds, so it cannot undo a claim; the database still stops a seat from being sold twice.
- A hold on an event that is not on sale is `SEATS_SOLD_OUT` with the message "This event is not on sale". Holds that
  already exist stay ACTIVE after a close and expire as usual.
- Gap: a hold saved in the instant an event closes can still get through. It expires, and checkout (Phase 18) must
  refuse closed events. A row lock on the event can close the gap; decide it in Phase 18, after measuring the cost in
  Phase 20.
- A seat added at the exact moment its event is published can be missed; publishing again offers it.
- Phase 18 scope: an order stays PENDING and its seat stays held until paying exists (Phase 31). The hold keeps running after
  checkout, so an unpaid order ends with its hold: expiry and release both cancel the PENDING order. A buyer who checks out
  late has little time to pay; a separate payment window can come with Phase 31. The library plan's return and overdue
  steps are dropped, and release takes their place.
- Checkout asks again safely: the same hold always gives the same order, with or without the same `Idempotency-Key`,
  because the database allows one order per hold. Release needs no key, because releasing twice changes nothing.
- This settles the Phase 17 gap: checkout refuses an event that is not on sale, so a hold that slipped in while an event
  closed cannot become an order. The row lock on the event is not added; revisit it only if the speed tests (Phase 20)
  show a need.
- If Redis fails after a release is saved, the hold is still released and the seat is not offered until the event is
  published again or the app restarts. A release at the exact moment of expiry can fail once with a server error; asking
  again gives `HOLD_EXPIRED`.
- A closed event gives `INVALID_STATE_TRANSITION` at checkout, but `SEATS_SOLD_OUT` when holding. `HoldResponse` now
  shows the hold `status`.
- Phase 19 counts requests per IP address, taken from the connection (`getRemoteAddr`), never from the
  `X-Forwarded-For` header, because a caller can write that header and dodge the limit. Behind a proxy or load balancer
  every caller would share the proxy's address; making the app read the real address is a deployment-time change.
- The limits are 100 requests a minute for everything and 10 a minute for `POST /auth/login`, with a 60-second sliding
  window. They are set by `RATE_LIMIT_REQUESTS`, `RATE_LIMIT_LOGIN_REQUESTS` and `RATE_LIMIT_WINDOW_SECONDS`. A login
  attempt is counted twice, once in the general count and once in the login count, so it also uses one of the 100.
- A refused request gets `RATE_LIMITED` (429) and a `Retry-After` header in seconds. `/actuator/health` is not counted.
- The limiter fails open: if Redis is down, requests go through and one warning is logged every 30 seconds. The cost is
  that nothing is limited while Redis is down; the benefit is that a Redis fault does not stop the whole API.
- The filter is registered in `RateLimitConfig`, not as a `@Component`, so the older web-only tests, which do not load
  Redis, still start. The test settings raise the limits to 1000000, and the rate limit tests set their own.
- The speed tests (Phase 20) send all requests from 127.0.0.1, so they must raise `RATE_LIMIT_REQUESTS` or they will
  be refused.
- Phase 20 measured the real app with k6: 1000 different buyers ask for 5 seats at once, 100 virtual users, one laptop
  with 2 cores (4 threads) running the whole stack. Every run was correct: exactly 5 holds and 995 `SEATS_SOLD_OUT`, no
  other answer, and PostgreSQL, Redis and the API agreed. Only the speed rule was missed.
- The runs, hold p95: pool 5 gave 1.56 s; pool 20 gave 501 ms and, repeated, 501 ms; pool 20 with the Redis claim first
  gave 378 ms. The rule is p95 under 150 ms. It is not reached, and the rule was not changed. The numbers are in
  `docs/benchmarks/contention-burst.md`; each is one run, and the other figures varied by tens of milliseconds between
  runs.
- The database pool is now 20 (`DB_POOL_SIZE`, default 20), which matches the pool PgBouncer keeps. It was 5, and
  hold requests waited for a connection. This was the biggest gain.
- A hold now asks Redis first. A refused request costs no database read, because the Redis keys hold the tenant and
  event ids and only the free seats of an event on sale. The transaction still checks the event and the seat before
  anything is saved, so a seat still cannot be sold twice. This replaces the earlier note that a hold on an event that
  is not on sale says "This event is not on sale": a draft event, another tenant's event, an unknown seat, a closed
  event and a taken seat all answer `SEATS_SOLD_OUT` (422) with "This seat is not available", because Redis cannot tell
  them apart once the last seat is gone. Another tenant's data is still hidden. The old message remains only if the
  event closes between the claim and the save.
- Moving the Redis claim first made p95 better, but not the other figures. What is left is not explained. A guess, not
  measured: with 2 cores the CPU is the limit. The final benchmark phase (Phase 42) runs the burst again on the full
  stack.
- The speed tests did not show a need for the row lock on the event (Phase 17 gap, settled in Phase 18), so it is not
  added.
- The bench data is fake: one tenant, 1 admin and 1000 buyers on `example.com`, one fake password hashed once, one event
  on sale with 5 seats. It is made only with the `bench` profile on an empty database, so every run starts from a fresh
  stack. k6 runs from its Docker image; the steps are in `bench/README.md`.
- Phase 21 writes events into `outbox_events` in the same database transaction as the change they describe, so both are
  saved or neither is. `OutboxWriter` does it, and it refuses to run outside an open transaction (propagation MANDATORY),
  so it cannot be used by accident in a way that loses that guarantee. Nothing sends the events yet; they stay PENDING
  until the relay of Phase 22.
- Five events are written: `HOLD_CREATED` when a hold is saved, `HOLD_EXPIRED` or `HOLD_RELEASED` when a hold ends, and
  `ORDER_CREATED` at checkout and `ORDER_CANCELLED` when an unpaid order is cancelled by the end of its hold. Each
  carries ids and times (and the price for an order), never names, emails or other personal data. The tests check that
  the buyer's email is not in a payload.
- Only changes that really happen write an event: a refused hold, an already ended hold, and a repeated checkout write
  none, so the 995 refused requests of the speed test cost nothing extra.
- A hold, an order or a release and its events go together. If writing an event fails, the hold, the order or the release
  is rolled back too (and a failed hold gives its Redis claim back). The tests make the event write fail on purpose to
  prove it.
- Checkout now runs in a transaction, because it saves the order and its event. Of two requests for the same hold sent
  together, the one that loses fails at the order save, before it writes an event, so there is one order and one event.
- The events of one change are ordered by `created_at`, for example `HOLD_CREATED`, `ORDER_CREATED`, `HOLD_RELEASED`,
  `ORDER_CANCELLED`. `ORDER_CANCELLED` also carries a `reason` naming the hold event that caused it.
- Nothing deletes old events yet. The rows stay until the relay marks them SENT, and cleaning up old SENT rows can be
  decided with the relay in Phase 22.
- Phase 22 sends the PENDING outbox events with a relay. `OutboxRelay.relayBatch` claims the oldest PENDING rows with
  `FOR UPDATE SKIP LOCKED`, gives each to the publisher and marks it SENT, all in one transaction. A row that another relay
  holds is skipped, not waited for, so two relays never take the same event. The race test runs four relays at once on a
  slow publisher and checks that each of 20 events is published exactly once.
- `OutboxPublisher` is the only thing the relay knows about where an event goes. For now `LoggingOutboxPublisher` writes
  the event type and the ids to the log, never the payload, and nothing leaves the app. The RabbitMQ publisher of Phase 23
  takes its place, and the logging one must then step aside so there is only one publisher.
- An event can be sent twice. If the app stops after the publisher took an event but before the transaction commits, the
  rows stay PENDING and are sent again. Nothing is lost, and whoever receives events must cope with a repeat (Phase 24).
- A publish that fails does not stop the batch: the event stays PENDING and its `attempts` goes up by one. There is no
  waiting between tries and no limit yet, so a failing event is tried again on every run. The FAILED status, backoff and
  the dead-letter queue are Phase 24.
- The job runs every 5 seconds (`allocata.outbox.relay-delay`) and keeps taking batches of 100 (`allocata.outbox.batch-size`)
  until one comes back not full. The test settings set the delay to 1h, so the job cannot mark events SENT while other
  tests still expect them PENDING; `OutboxRelayJobTest` sets its own short delay.
- Nothing deletes old events yet. SENT rows stay in `outbox_events`; cleaning them up is left for later.
- Phase 23 sends the events to RabbitMQ. `RabbitTopologyConfig` declares one durable topic exchange `allocata.events` and
  one durable queue `allocata.events.queue`, bound with the key `#`, so the queue gets every event. Spring declares them
  when it first connects. One queue for all events is enough for now; a queue for the email or the waitlist can be added
  with its consumer, taking only the keys it needs.
- `RabbitOutboxPublisher` sends the payload as the body, with the event type as the routing key (`HOLD_CREATED` becomes
  `hold.created`) and the event id, type and tenant id as headers, never anything personal. The message is persistent.
  It waits up to 5 seconds (`allocata.outbox.confirm-timeout`) for RabbitMQ to confirm it saved the message. Without a
  confirm, or if RabbitMQ cannot be reached, it throws, so the relay leaves the event PENDING.
- The tests prove the throw with an unreachable RabbitMQ. A real refusal by a healthy RabbitMQ is not tested, because it
  is hard to cause. A message sent while the queue or its binding is missing would be confirmed and then dropped, because
  the "mandatory" flag is off; Spring declares both on every connection, so it needs someone to delete them.
- `allocata.outbox.publisher` picks the publisher: `rabbit` (the default) or `logging`. Only one is active, which settles
  the clash noted in Phase 22. The test settings use `logging`, so the older tests need no broker.
- `OutboxEventConsumer` listens on the queue and logs the event type and the ids, never the body. A message with no event
  type is rejected and not put back, and `default-requeue-rejected` is off, so any failing message is dropped and logged
  instead of coming back again and again. This is a stop-gap: Phase 24 sends such messages to a dead-letter queue.
  `allocata.queue.consumer-enabled` turns the consumer off, which the test settings do, so older tests do not read the
  queue of a local RabbitMQ.
- Delivery is at least once, so an event can arrive twice (see the Phase 22 decisions). The consumer only logs, so a repeat
  does no harm yet; making real consumers safe against repeats is Phase 24.
- `EventRoundTripTest` runs the whole trip on PostgreSQL, Redis and RabbitMQ containers: a hold writes its event, the relay
  job sends it, the consumer receives it with the same ids, and the row ends SENT.
- Phase 24 makes failures safe. `RabbitTopologyConfig` adds a dead-letter exchange `allocata.events.dlx` (fanout) and a
  queue `allocata.events.dlq`, and the events queue sends its rejected messages there with their body, headers and routing
  key kept. RabbitMQ will not change a queue that exists, so a local RabbitMQ needed the old `allocata.events.queue` deleted
  once. Nothing reads or resends the dead-letter queue: a person looks at it in the RabbitMQ web page, and the dashboard
  of a later phase is meant to show its size.
- A failed message is tried again inside the consumer: 5 tries in all (the first and 4 retries), waiting 1, 2, 4 and 8
  seconds, set by `spring.rabbitmq.listener.simple.retry` in `application.yml`. The waiting happens in the listener
  thread, so it holds up that consumer; that is fine at this size, and retry queues with a time-to-live would avoid it
  at the cost of much more setup. A message the consumer rejected on purpose (no event type) is not retried.
- When the last try fails, a `RejectAndDontRequeueRecoverer` rejects the message without putting it back, so it goes to
  the dead-letter queue. Without that bean Spring would drop it. `default-requeue-rejected` stays off, so no failing
  message can come back to the events queue.
- `OutboxEventHandler` does the work for an event. For now `LoggingOutboxEventHandler` only logs the type and the ids,
  never the payload. The consumer logs "Received event" on every try and the handler logs "Handled event" once.
- The relay now backs off (migration `V18`, column `next_attempt_at`). A failed event waits 5, 10, 20 and 40 seconds (at
  most 5 minutes, `allocata.outbox.retry-delay` and `retry-max-delay`), and after 5 failed attempts
  (`allocata.outbox.max-attempts`) it becomes FAILED and is never claimed again. This replaces the Phase 22 behaviour of
  trying again on every run without a limit. A FAILED event needs a person; nothing resends it yet.
- The claim query takes the time as a parameter, so the tests move time forward instead of waiting.
- Consumers skip events they already handled (migration `V19`, table `processed_events`, key: handler name and event id).
  `EventDeduplicator` saves the row and does the work in one transaction, so work that fails leaves no row and is tried
  again. Only what the work saves in this database is rolled back: a real handler that sends an email cannot take it
  back, so such a handler must keep that in mind. Old rows in `processed_events` are not cleaned up yet.
- The whole test suite now takes about 10 minutes, because almost every test class starts its own containers and
  `BenchSeedTest` alone takes about 2 minutes. A speed-up (cheaper password hashing in that test, shared containers) is
  not done yet.
- Phase 25 builds the waitlist line. `WaitlistService.join` lets a buyer in only when the event is on sale and no seat is
  AVAILABLE; otherwise the new error `SEATS_AVAILABLE` (409) tells them to hold the seat instead. Joining twice returns the
  same entry and the same place, and writes no second row. Two joins by the same buyer at the same moment also give one
  entry: the database allows one entry per buyer per event, and the service reads the winner's entry when it loses.
- The service has no transaction of its own, so each repository call is a short transaction. That is what lets the join
  recover from the database refusing a second entry; one big transaction would be broken after the refusal.
- The place is counted, not stored: it is the number of WAITING entries that joined earlier, plus one (ties at the same
  moment go by id). So when someone ahead is promoted or cancelled, everybody behind moves up with nothing to update. Only
  WAITING entries are in the line; `GET /events/{eventId}/waitlist/me` answers 404 for a buyer who is not waiting, whether
  they never joined or were promoted or cancelled.
- The place told at join time is a snapshot. The time of joining is set in the app just before the insert, and commits can
  finish in another order, so when many buyers join at the very same moment two of them may briefly be told the same place.
  Once everybody is in, the places are 1 to N with no gaps and no repeats; `WaitlistFifoTest` checks that. An exact place at
  join time would need a counter or a lock per event, which is not built.
- `POST /events/{eventId}/waitlist` answers 201 for a new entry and 200 for an existing one. Both endpoints are for buyers
  only (`SecurityConfig`), and the buyer and the tenant come from the token. An event of another tenant is NOT_FOUND.
- There is no way to leave the waitlist yet, and nobody is promoted. Those are the next phase. The tests that need a
  promoted or cancelled entry set the status with plain SQL.
- Phase 26 promotes the first buyer in line. `WaitlistPromotionService.promoteNext` takes the oldest WAITING entry of an
  event (`claimOldestWaiting`, `FOR UPDATE SKIP LOCKED`, same order as the places), makes it PROMOTED and writes a
  `WAITLIST_PROMOTED` outbox event with ids only, in one transaction. Skipping locked rows means two promotions at the same
  moment take two different buyers, like the relay does with events.
- `WaitlistPromotionHandler` reacts to `HOLD_EXPIRED` and `HOLD_RELEASED`. It ignores `ORDER_CANCELLED`, because ending a hold
  writes both a hold event and an order event, and reacting to both would promote two buyers for one seat. The tenant comes
  from the message header and the event id from the payload. An ending event without them can never work, so the handler
  throws and the message goes through the retries to the dead-letter queue.
- `RoutingOutboxEventHandler` gives each event to the logging handler and the promotion handler, and the whole router is wrapped
  in the deduplicating handler. The wrapper's transaction also holds the promotion, so the promotion, its outbox event and the
  note that the event was handled are saved together or not at all. The handler name in `processed_events` is now
  `RoutingOutboxEventHandler`, so an old event delivered again after this change would be handled once more.
- This changes a Phase 25 rule. `GET /events/{eventId}/waitlist/me` now answers 200 with the status PROMOTED and no place for a
  promoted buyer, because 404 hid the good news from them. A cancelled buyer, or one who never joined, is still 404, and
  joining again after a promotion is still refused with INVALID_STATE_TRANSITION.
- The seat is not kept for the promoted buyer. Until the claim window of the next phase, anyone can still take the free seat,
  so a promotion only records who is next. Nothing sets an entry to CANCELLED or lets a buyer leave yet; the tests that need
  it set the status with plain SQL.
- There is no priority. The master plan lets a priority beat an earlier join, but the table has no priority column and nothing
  would set it, so the line stays first come, first served.
- `WaitlistPromotionRoundTripTest` runs the whole trip on Postgres, Redis and RabbitMQ containers: the only seat is held, two
  buyers join, the hold is released, and the first buyer becomes PROMOTED while the second keeps waiting.
- Phase 27 holds the freed seat for the promoted buyer. The claim window is an ordinary seat hold with a longer time
  (`allocata.waitlist.claim-window`, 48 hours by default, a few seconds in tests), so no delayed message in RabbitMQ was
  needed: the existing hold expiry does the waiting, writes `HOLD_EXPIRED`, and the Phase 26 promotion passes the seat on.
  A RabbitMQ delay could not be cancelled when a buyer gives the seat back early, and would have been a second clock next to
  the hold row.
- `WaitlistPromotionService.promoteNext` now takes the freed seat. `HoldService.holdForPromotion` asks Redis first, like a
  normal hold, then saves the hold and its `HOLD_CREATED` event in the transaction the caller already has open. If someone
  else took the seat, the buyer already holds a seat of the event, or the event is no longer on sale, nobody is promoted and
  the line stays as it is. The `WAITLIST_PROMOTED` event now also carries `seat_id`, `hold_id` and `expires_at`.
- Two small gaps remain. For a few seconds after a hold ends, a fresh buyer can still take the free seat before the promotion
  runs; then nobody is promoted. And the Redis claim happens inside the transaction, so if the database fails at the very end
  of it, the claim can stay until the app restarts and `FreeSeatLoader` rebuilds the free seats. Failures inside the method
  are undone. Closing the first gap would mean keeping freed seats out of Redis while someone waits, which is a bigger change.
- A buyer who already holds a seat of the event is skipped, and keeps their place; the next hold ending tries them again.
- `GET /events/{eventId}/waitlist/me` shows `hold_id` and `expires_at` for a promoted buyer who holds the seat
  (`WaitlistPlace`, `SeatHoldRepository.findActiveByBuyerAndEvent`). They check out with the ordinary `POST /orders`.
- When the hold of a promoted buyer ends, by expiring or by being released, `expirePromotion` makes the entry EXPIRED
  (migration `V20`) and the handler then promotes the next buyer, both in the transaction of the deduplicating wrapper. The
  entry only expires if the buyer holds no other seat of the event, so an older hold ending late cannot cancel a newer
  promotion. An EXPIRED buyer sees the status EXPIRED with no place and no hold, and cannot join again. `buyer_id` is now
  required in the ended-hold events the handler reads; it was always written.
- There is no payment yet, so checking out does not end the hold: it still expires and cancels its pending order, as holds
  always did. A real payment is a later phase. Nothing sends the buyer a message either; that is the notification worker.
- `WaitlistClaimRoundTripTest` runs the whole window on Postgres, Redis and RabbitMQ with a 2 second window and checks the
  promotions the app wrote and where each buyer ends up, not who holds the seat at a given moment, because that depends on
  the clock.
- The whole test suite now has 334 tests and takes about 10 minutes. A measured run (9 min 28 s, 56 classes, 38 of them with
  their own Postgres) showed the cost is starting containers once per class. Sharing them across classes would save the
  most but is risky, because some tests count or delete every row; a cheaper password hash in `BenchSeedTest` is safe and
  saves about a minute. Neither is done yet.
- Phase 28 is a circuit breaker written by hand, with no library, in the `breaker` package. Nothing uses it yet: the notification
  worker of the next phase will ask `CircuitBreakerFactory.named("notification")` for its breaker.
- Any `RuntimeException` from the call counts as a failure, and it goes on to the caller unchanged. There is no list of
  exceptions that should be ignored, because the only user so far is a provider call where any failure means trouble. A refused
  call (`CircuitOpenException`) is not counted, so the breaker cannot keep itself open.
- The window counts calls, not time. The breaker only judges a full window of 20 calls, so fewer than 20 calls can never open
  it, even if all of them failed. The price is that a service with very little traffic is noticed slowly. The rule uses a whole
  percent (`allocata.breaker.failure-rate-percent`, 50) and counts "more than" that: 10 failures out of 20 keep it closed and
  11 open it. A whole number avoids the rounding errors of a fraction such as 0.3.
- An open breaker refuses calls with `CircuitOpenException` for the cooldown (30 seconds). There is no timer in the
  background: the cooldown is checked when a call arrives, so `state()` says OPEN until the first call after it.
- After the cooldown the first call is the canary and the state is HALF_OPEN. It is picked under one lock, so of many threads
  only one is the canary and the others are refused. One canary that works closes the breaker and wipes the window, so old
  failures cannot open it again at once. A canary that fails opens it again with a new cooldown. The result of a call that
  was already running when the breaker opened is ignored. The real call always runs outside the lock.
- The breaker lives in memory, one for each name in each application instance. Instances do not share state, and a restart
  starts closed. Sharing it through Redis would be slower and is not needed yet.
- Each change of state is logged with the name and the counts (`opened: 11 of the last 20 calls failed`), never the result,
  the arguments or the exception message of a call, because they can hold personal data. Refused calls are not logged, so an
  open breaker does not flood the log.
- `CircuitBreakerTest`, `CircuitBreakerRecoveryTest`, `CircuitBreakerRaceTest` and `CircuitBreakerSettingsTest` need no
  database or containers. A clock the test moves by hand (`MovableClock`) replaces waiting, so they take well under a second.
  The race test holds the canary inside its call with a latch, so the other threads really arrive while it runs. It uses 32
  threads instead of the 20 of the plan, and checks 31 are refused.
- A demo, a metrics gauge for the state and a dashboard were left out. The log line is the only way to watch a breaker for now.
- Phase 29 sends one kind of message: when a buyer is promoted from the waitlist, `NotificationHandler` reacts to
  `WAITLIST_PROMOTED` and tells them a seat is held until a given time. It is a separate event from the one that makes the
  promotion, so a message that cannot be sent is tried again by itself and never undoes the promotion. The text is a fixed
  English sentence, with no templates or languages yet, and nothing is sent when a claim window is about to end.
- `FakeNotificationProvider` is the only provider. No real email or SMS service is called and no account is needed. It keeps
  the last 100 messages in memory, can be switched to down, and counts the messages sent and the sends it refused, so tests
  can see them.
- The event holds ids and a time, no address. The handler looks the buyer up by `buyer_id`, and a user of another tenant is
  treated as unknown. `Notification.toString` hides the address and the text, and the logs never hold them or the message of
  an error.
- `NotificationSender` calls the provider inside the breaker named `notification`, with the default settings of Phase 28 (20
  calls, more than 50 percent, a 30 second cooldown). All senders of one application instance share that breaker. It is the
  first user of the circuit breaker.
- There is no second retry queue. The handler throws, so the consumer's retries run (5 tries, waiting 1, 2, 4 and 8 seconds)
  and then the message goes to the dead-letter queue. A buyer who is unknown, or an event without `buyer_id` or `expires_at`,
  can never work, but it still goes through the 5 tries before the dead-letter queue. That wastes a few seconds and keeps the
  code simple.
- Known gaps. The send runs inside the database transaction of the deduplicating handler; that is fine for a fake that answers
  at once, but a real provider would need the call moved out. A message can be sent twice: if the send works and the database
  fails right after, the event is tried again. The retries last about 15 seconds in all, shorter than the 30 second
  cooldown of the breaker, so an outage longer than that ends in the dead-letter queue, and a refused send still uses up one
  of the 5 tries. Replaying the dead-letter queue is not built yet.
- `NotificationRoundTripTest` runs the whole trip on Postgres, Redis and RabbitMQ containers, with the retry waits cut to 200
  ms to 1 s, and takes about 25 seconds. The breaker does not open in it, because so few failures cannot trip a window of 20;
  the opening is covered by `NotificationSenderTest` and `NotificationHandlerTest`. A demo was left out again.
- Phase 30 builds the code on top of the ledger table of Phase 6. `LedgerService.post` writes a debit and a credit of the same
  amount in one database transaction, between two different accounts of the enum `LedgerAccount` (`CASH` and `TICKET_REVENUE`,
  stored as text). The amount must be greater than zero and the service puts the minus sign on the credit itself, so a caller
  cannot post a "negative payment". A bad amount or two equal accounts throw a plain `IllegalArgumentException` and write
  nothing, because they are bugs of the caller.
- A balance is never stored. `LedgerService.balance` adds up the signed rows of a tenant and an account with a SUM, as a `long`
  because many amounts can add up to more than an `int`. The signs stay as in the rows (debit positive, credit negative), so
  `TICKET_REVENUE` is negative after sales, and `LedgerService.total` of a tenant must always be 0. Migration `V21` adds an
  index on tenant and account that also holds the amount, so the sum can be read from the index.
- A mistake is fixed by `LedgerService.reverse`: a new transaction with every row copied and its sign flipped, whose rows name
  the transaction they undo (`reverses_transaction_id`, migration `V22`). A transaction can be reversed once and a reversal
  cannot be reversed. The service checks first, for a clear answer, and a unique index decides when two requests arrive
  together; the second gets the same refusal. The refusals are `ApiException` (`NOT_FOUND` for an unknown transaction or one
  of another tenant, `INVALID_STATE_TRANSITION` for a second reversal), because a request can cause them from Phase 31 on.
  The reversal rows share the transaction they undo, so the unique index includes the account: it holds for every transaction
  that posts each account once, which is all `post` writes. A part refund is not a reversal; it is a normal posting the other
  way. `findByTransactionId` ignores the tenant and stays for the tests only; the service uses the lookup with a tenant.
- Phase 30 has no endpoint and nothing in the ledger points to an order, an idempotency key or a currency. The charges and
  balance endpoints, the idempotency key and the link to orders come with Phase 31. Orders still have no REFUNDED status.
- A full test run in Phase 30 failed in three waitlist tests that had nothing to do with the ledger. Their join time came from
  `Instant.now()`. On this Windows machine the clock moves only about every 2 ms, so buyers who joined together got the same
  time and were ordered by their random ids, and Java keeps 100 nanoseconds while PostgreSQL keeps microseconds, so a time
  could look earlier or later than its stored copy. Two buyers got the same place (1, 2, 3, 3, 5) and the wrong buyer could be
  promoted. `JoinClock` now gives each entry a time cut to whole microseconds and later than the one before, so the line
  keeps the order of joining. Two application instances share no clock and can still tie in the same microsecond; then the
  id decides and the places stay consistent. `WaitlistJoinTimeTest` covers it.
- `LedgerServiceTest`, `LedgerBalanceTest`, `LedgerReversalTest` and `LedgerBalancedTest` run on a throwaway Postgres. They do
  not run inside a transaction of their own, because the database checks that a transaction adds up to zero at COMMIT. The
  ledger cannot delete rows, so each test uses its own tenants. `LedgerBalancedTest` runs 100 postings and then payments,
  part refunds and double reversals from many threads and checks that every transaction has two rows that add up to zero. A
  demo was left out again. The whole test suite has 401 tests and takes about 12 minutes.
- Phase 31 makes the payment pretend: no card, no provider, no gateway. `ChargeService.charge` pays the whole price of one
  pending order in one database transaction: the order becomes PAID, the hold CONVERTED, the seat SOLD, `CASH` and
  `TICKET_REVENUE` get the price, a `charges` row is saved and an `ORDER_PAID` event is written to the outbox. Everything
  changes or nothing does. There are no partial payments and one currency. The event holds ids and the price only, and
  nothing acts on it yet, so the buyer gets no message.
- The `Idempotency-Key` of a charge is kept in PostgreSQL, in the `charges` table (migration `V23`), in the same transaction as
  the change. The order is unique and so is the key per tenant and buyer, so the database stops a double charge even if the
  code is wrong. A repeat looks the key up first and gets the first charge back, and `ChargeService.Result` says whether it
  was a repeat, so the endpoint answers 201 or 200. If two requests with one key arrive together, the loser fails with a
  duplicate, a seat version or an "already paid" error, and then looks the key up again and returns the winner's charge. The
  same key for another order is `VALIDATION_FAILED` (400); no new error code was added. A new key for an order that is already
  paid is `INVALID_STATE_TRANSITION`. An order of someone else, or of another tenant, is `NOT_FOUND`.
- A free order (price 0) is paid with no ledger posting, because the ledger refuses an amount of 0. Its charge has no
  `ledger_transaction_id`, and a check in the database says a charge with money must have one.
- Payment against the end of a hold: the first plan was that the seat `@Version` alone picks one winner, and it does, but
  `ChargeRaceTest` showed it is not enough. A payment and a release started together deadlocked in PostgreSQL in 14 of 30
  rounds, because they locked the order and hold rows in opposite orders, and PostgreSQL cancelled one with a 500. The fix is
  that `ChargeService` locks the hold row first (`SeatHoldRepository.findByIdForUpdate`) and reads its status after the lock.
  Release and expiry change the hold first too, so the other side waits instead of deadlocking (later they were made to lock it
  as well, see the Phase 32 decisions). The seat version stays as the last guard. The expiry sweep cannot race a payment at one instant, because both check the clock, so the test races the sweep
  within a hold that lives 20 to 80 ms, and races the release at once.
- `GET /ledger/balance` is for an `ADMIN` and shows the balance of each account of the admin's own tenant, each one a SUM of
  the rows, and the total, which must be 0. It has no paging and no date range, because there are only two accounts. The paths
  are under `/ledger`, so `SecurityConfig` has two rules of its own and the `/admin/**` rule does not cover them.
- A payment never touches Redis, so a buyer who paid stays in the holders set while the app runs. `FreeSeatLoader` now builds
  the set from ACTIVE and CONVERTED holds, so a restart keeps the one-seat-per-buyer rule for a paid seat. Only an ended hold
  (expired or released) lets the buyer go.
- Known gaps of Phase 31: there is no refund endpoint and orders still have no REFUNDED status, though the ledger can
  reverse a payment. A buyer pays inside the hold window, with no separate payment window. The hold and checkout endpoints
  still use the Redis idempotency service. The `OrderResponse` comment still says paying does not exist.
- `ChargeServiceTest`, `ChargeRepeatTest`, `ChargeEndpointTest` and `ChargeRaceTest` run on throwaway containers (the first two
  on Postgres only, without a transaction of their own, because the service opens its own). Each test has its own tenant,
  because the ledger cannot delete rows. `ChargeRaceTest` runs 100 buyers paying at once, 10 requests with one key, and 30
  rounds of a payment against a release or the sweep. It depends on timing, so a failure in CI is worth a look. A demo was left
  out again. The whole test suite has 428 tests and takes about 12 minutes.
- Phase 32 replaces the daily fines job of the master plan. A ticket is not lent out, so there are no late returns, and the part
  that stays is a daily job that posts to the ledger once per day and is safe to run twice. Here it posts a platform fee: for each
  tenant and each day that is over, it adds up the charges and posts a share of the sum, a debit on `TICKET_REVENUE` and a credit
  on the new account `PLATFORM_FEE`, so the ledger still adds up to 0 and `GET /ledger/balance` shows the new account without any
  change. The share is the setting `allocata.settlement.fee-percent`, 5 by default, a made-up number. The fee is the sum times the
  percent, rounded down. A day is 00:00 to 00:00 UTC. A fee of 0 makes a settlement row and no posting, because the ledger
  refuses an amount of 0.
- The `settlements` table (migration `V24`) has one row per tenant and day, with a unique key on both, and it keeps the number
  of charges, the sum, the percent that was used and the fee, so a row still explains itself after the setting changes. The row
  and the posting are saved in one database transaction, so the fee is posted if and only if the day is marked settled. The
  same migration adds an index on charges by tenant and time for the sum of a day.
- Only a day that is over is settled, because a charge made later today would be missed for good: `settle` refuses today and
  the future, and the query for due days only looks at charges before 00:00 UTC today. `settleDueDays` finds every tenant and
  day that has a charge and no settlement, oldest first, so after downtime the next run settles every missed day. Each day is
  its own transaction, a day that fails is logged (day and tenant id) and counted, and the others go on; a failed day stays due
  and is tried again at the next run. `settle` uses a `TransactionTemplate` and not `@Transactional`, because a method that
  calls another method of its own class skips `@Transactional`, and then the posting and the row would not be saved together.
- A repeat is safe in two ways. `settle` first looks whether the day has a row and returns empty if it has, so a second run adds
  up and posts nothing. If two runs reach the same day together, the unique key lets one save and the other waits and fails, is
  rolled back with its posting, catches the duplicate error, sees the day is settled and returns empty. Empty means this call
  settled nothing, which covers a day without charges and a day that was already settled. The fee is posted once in both cases.
- `SettlementJob` runs `settleDueDays` with the settings `allocata.settlement.initial-delay` (30 s, short so that a restart
  settles missed days soon), `delay` (1 hour, counted from the end of a run, so runs never overlap) and `fee-percent`.
  `SettlementProperties` checks them when the app starts. The job logs how many days were settled and how many failed, and nothing
  else, and a whole run that fails is logged and tried again later. It can run in several instances because of the rules above.
  There is no on and off switch.
- While Phase 32, step 1 was tested, a full run failed in `ChargeRaceTest` of Phase 31: an order was PAID and its seat SOLD, but its
  hold was EXPIRED. The expiry sweep had read the hold as ACTIVE, a payment committed, and the sweep then wrote EXPIRED over the
  paid status; the seat version did not stop it, because the sweep only frees a seat that is HELD and this one was SOLD. The fix,
  made in its own pull request, is that `HoldExpiryService.expire` and `HoldReleaseService` lock the hold row first too, with
  `findByIdForUpdate`, so payment, expiry and release all take turns. After a payment, expiry does nothing and a release is
  refused with `INVALID_STATE_TRANSITION`, so the raw 500 noted as a gap in Phase 31 is gone. `HoldEndLockTest` plays the payment
  by hand, holding the lock, and checks both cases. It was not run against the old code to prove that it fails there.
- Known gaps of Phase 32: there are no refunds, so the sum of a day only goes up; when refunds come, a settled day will need an
  adjustment. A day whose fee does not fit in an int (about 21 million dollars at 100 percent) cannot be settled; it is counted
  as failed, stays due and is logged at every run. Every run reads the charges before today to find the due days, which is fine
  for now and can be limited to recent days later. The fee percent is the same for every tenant, in one currency. Nothing lets a
  person read the settlements or start a run; only the balance shows the fee. The tests with threads and the job test depend on
  timing, so a failure in CI is worth a look. A demo was left out again.
- `SettlementServiceTest`, `SettlementCatchUpTest` and `SettlementRaceTest` run on a throwaway Postgres, without a transaction of
  their own, because the database checks each posting at COMMIT; each test has its own tenants, because the ledger cannot delete
  rows, and the catch-up and race tests empty the charges table before each test so a run sees only that test's charges.
  `SettlementJobTest` starts the whole app with the job set to run every second and a fee of 10 percent. The whole test suite
  has 452 tests and takes about 12 minutes.
- Phase 33 adds a second pair of eyes to the ledger. `ReconciliationService.check(tenantId)` compares the ledger of one tenant with the charges, settlements and orders that should have caused it, and returns a report with a list of mismatches. Each mismatch has the name of the check (`ReconciliationCheck`), the id of the charge, settlement or order it is about (or null for a difference of the whole tenant), the expected number and the actual number, in cents; for the checks that count, the numbers are a count of rows or of charges. It only reports. The ledger cannot be edited, so what to do about a difference is for a person to decide, and a fix is a reversal.
- The checks are: the ledger total is 0; `CASH` equals the sum of the charges; each charge with a price has exactly its two rows (`CASH` +amount and `TICKET_REVENUE` -amount); `TICKET_REVENUE` equals minus the charges plus the settlement fees; `PLATFORM_FEE` equals minus the settlement fees; each settlement with a fee has exactly its two rows (`TICKET_REVENUE` +fee and `PLATFORM_FEE` -fee); each settlement's stored sum equals the charges of its day as they are now; each PAID order has exactly one charge of its price; and each charge belongs to a PAID order. The `TICKET_REVENUE` balance check is not in the plan. It was added because the two sides of a fee posting must also agree on the revenue account.
- The reconciliation reads with plain SQL through `JdbcTemplate` and does not use `LedgerService`, on purpose: a check must not rely on the code it checks. All the reads of one tenant run in one read-only transaction at the isolation level REPEATABLE READ (a `TransactionTemplate`), so they all see the same moment. Without this, a payment that commits between two reads would look like a mismatch. At most 100 differences of one kind are reported in one check, oldest first, so a broken ledger cannot flood a log; the rest are not shown until the first ones are dealt with.
- Because the new checks need PAID orders, the test helper of step 1 (`ReconciliationServiceTest`) was changed in step 2 to mark the order PAID when it pays, and two of its tests now expect the extra mismatches that follow from a changed or deleted charge. A free charge (price 0) has no ledger transaction and is left out of the row checks. Until refunds exist, a reversal of a payment shows up as a mismatch (the cash balance falls below the charges), which is right: nothing yet tells the reconciliation that the reversal was meant. A charge made later on a day that is already settled shows up as a `SETTLEMENT_GROSS` mismatch, because the stored sum no longer matches the day.
- The tests make a difference in two ways. Where the ledger itself must be edited, the test switches the database triggers off for its own connection with `set session_replication_role = replica` (the Testcontainers user is a superuser) and back on after; this is the only way past the append-only trigger and the balance trigger, and it is never done in main code. Charges, settlements and orders can be changed directly. The job and endpoint tests save a charge with a ledger transaction id that does not exist, which gives a cash mismatch.
- `ReconciliationJob` runs `checkAll` for every tenant (`TenantRepository.findAll`) with the settings `allocata.reconciliation.initial-delay` (1 minute) and `delay` (1 hour, counted from the end of a run, so runs never overlap). `ReconciliationProperties` checks them when the app starts. Each mismatch is one WARN line with the tenant id, the check name, the subject id (not in the plan; it is only an id and lets a person find the row) and the expected and actual numbers. Each run ends with one INFO summary line with the counts. A tenant that cannot be checked is logged with its id and skipped, and a whole run that fails is logged and tried again later. The log has no names or emails. It only reads, so it can run in several instances. There is no on and off switch. The job now runs in every Spring test context, but it starts after a minute and only reads and logs.
- `ReconciliationJobTest` starts the whole app with the job set to run every second and the settlement job pushed out to an hour, so it cannot post to the ledger under the test. The test for a failing tenant uses a spy on `ReconciliationService` that throws for every tenant except one. It shows that the failure and the other tenant's mismatch are logged in the same period, but not in which order `findAll` returns the tenants, so it does not prove that a failure comes first.
- `GET /ledger/reconciliation` (`ReconciliationController`) is for the `ADMIN` role, like `GET /ledger/balance`, and runs the check for the tenant in the token now. There is no tenant in the request, so nobody can check another tenant, and nothing is stored, so the answer is always current. The response (`ReconciliationResponse`) has `ok` and the list of differences with `check`, `subjectId`, `expected` and `actual`. A buyer gets 403 `FORBIDDEN` and a caller without a token 401 `UNAUTHORIZED`.
- Known gaps of Phase 33: nothing is fixed automatically, and there is no refund flow that would explain a reversal. There is no paging and no caching on the endpoint; each call runs the whole check, which reads all the charges of the tenant, and the job does the same for every tenant every hour, which is fine for now and can be limited later. Differences beyond the first 100 of a kind are not shown. Nothing sends an alert; a warning in the log is all there is. The job and endpoint tests depend on timing, so a failure in CI is worth a look. A demo was left out again.
- The test suite now has 478 tests. A full run takes about 18 to 20 minutes on the author's PC, not the 12 minutes that the notes of earlier phases say; most of that is the many classes that each start their own containers, and `BenchSeedTest` alone takes about 100 seconds.
- Phase 34 makes the console log JSON, one object per line, with the structured logging of Spring Boot, so there is no new dependency. The default layout is `logstash`, and `LOG_FORMAT` chooses another (`ecs`, `gelf`). An empty value gives plain text, and only then is `logging.pattern.level` used; this is why it was kept, not removed as step 1 planned. Plain text was checked once by hand with the property, not by a test and not with the environment variable.
- Logging is set up once per test run, by the first app that starts, so a test for plain text cannot share a run with `StructuredLogTest`. There is no plain-text test.
- A scheduled run (settlement, reconciliation, expiry sweep, outbox relay) has a run id like `settlement-3f2a9c1e` in the same field, `correlationId`, as a request. It has no trace id.
- `outbox_events` has two nullable columns, `correlation_id` and `trace_id` (`V25`), with database checks on their shape. `OutboxWriter` leaves out a value that is not safe, so a log id can never make a hold or a payment fail. The ids are not part of the payload.
- The relay sends the ids saved on the row as the headers `correlation-id` and `trace-id`, not the id of its own run. The consumer checks them again (`LogContext.restore`), because anyone who can write to the queue can set headers, and removes them after each message, because the thread is reused. A retried message keeps its headers, so nothing had to be copied.
- Known gaps of Phase 34: lines that Spring logs between the tries of a message, or after the last one, are outside the consumer's block and have no ids. A line of the relay about one event shows the run id, not the id of the request that wrote the event. The logs only go to the console; nothing collects or searches them.
- The test suite now has 504 tests. Two full runs on the author's PC took about 15 minutes. The times in the notes of earlier phases are from their own time.
- Phase 35 adds a live stream of events for admins, `GET /telemetry/events`, with Server-Sent Events. It is ordinary HTTP and uses Spring's `SseEmitter`, so there is no new dependency.
- `TelemetryListener` reads a temporary queue of its own on the events exchange (exclusive, deleted when the app disconnects), one for each app instance, so every instance gets every event and the consumer's work queue is not touched. It reads only headers. `allocata.telemetry.listener-enabled` turns it off, as the tests do. Running two instances at once was not tried.
- A message has `type`, `event_id`, `time` and `correlation_id`, and nothing else. `time` is when the app received the event, not when it happened, because the queue message carries no event time. The correlation id is kept so an event can be found in the logs; a caller chooses it, so it can contain any text that passes the safe-id rule, a name without spaces too.
- `TelemetryConnections` allows 100 open streams per instance (`max-connections`), sends a comment every 15 seconds (`heartbeat`) to find clients that are gone, and ends a stream after 30 minutes (`connection-time`). One stream too many gets 429 `RATE_LIMITED`. For that, `GlobalExceptionHandler` now sets the content type of every error to JSON, also for a caller that asked for `text/event-stream`.
- Known gaps of Phase 35: there is no replay; the 100 streams are shared by all tenants, so one tenant can use them all; events are written to the streams one after another, so a very slow client can delay the others; the heartbeat runs on the same scheduler as the background jobs; a stream stays open after the admin's token expires, until it ends. The timeout test imitates the server instead of waiting, the stream was tested with `MockMvc` and not over a real network connection, and a demo was left out again.
- The test suite now has 521 tests. The last full run on the author's PC took about 18 minutes.
- Phase 36 adds the first frontend, a Next.js 16 app in `ui/` with React 19 and TypeScript 5.9 (7 is a rewrite and was not tried). `package-lock.json` is committed. Node 20.9 or newer is needed; it was built with Node 26.
- The browser talks only to the Next.js server. That server keeps the token in an `HttpOnly`, `SameSite=Strict` cookie and adds it when it calls the app, so the app needs no CORS change. The page reads the role from the token only to decide what to show; the app checks the token on every call. A login form sent from another site is refused. The cookie is `Secure` only over https, because a laptop serves plain http.
- Next.js telemetry is off through `ui/scripts/next.mjs`, so the app must be started with `npm run ...`; `npx next` would skip it. `next.config.mjs` also stops `next dev` from writing files with instructions for AI tools. `next dev` still asks the npm registry for the newest version.
- The live list reads the stream with `fetch`, not `EventSource`, so it sees the status code and can go to the login page when the login has ended. It keeps the newest 50 events, shows a repeated event once and connects again 3 seconds after a stream ends.
- `GET /admin/seat-counts` counts the `AVAILABLE` seats of events on sale and the `ACTIVE` holds of the admin's tenant. `GET /admin/queue-counts` counts the messages in the events queue and the dead-letter queue of the whole system, without the ones a consumer is working on. The page asks every 5 and every 10 seconds.
- Known gaps of Phase 36: the UI has no automated tests and CI does not build it; it was checked by hand in a browser and with requests to the running app, and connecting again after a stream ends was not tried. Every call comes from the Next.js server, so all users of the dashboard share one rate limit of the app (100 requests and 10 logins a minute), and one open tab uses about 18 requests a minute. Logging out removes the cookie but the token stays valid until it expires. The dashboard is not part of Docker Compose.
- The Java test suite now has 525 tests. The last full run on the author's PC took 23 minutes, so the time limit of the CI job was raised from 20 to 25 minutes.
- `POST /chaos/fault` takes a fault (`SLOW_CONSUMER`, `PAUSE_RELAY`, `PAUSE_CONSUMER` or `FAIL_NOTIFICATIONS`) and the seconds it lasts; 0 switches it off. A fault lasts at most 5 minutes (`allocata.chaos.max-duration`). It is kept in memory, so a restart ends it and each instance has its own.
- The slow consumer waits 2 seconds before each event (`allocata.chaos.slow-consumer-delay`), before the database transaction starts, so no connection is held while it waits.
- A paused consumer is stopped inside the app, not killed. It finishes the message in hand and returns the ones it had fetched to the queue. The app looks for the fault every second.
- Failing notifications: sending works again after the fault ends, but a failed message is retried for only about 15 seconds and then goes to the dead-letter queue. Nothing sends it again from there.
- Known gaps of Phase 37: the recovery test covers the paused consumer only; the other faults are tested one at a time. The faults have no buttons yet (Phase 38). After the recovery test, Java took more than 30 seconds to stop and Maven forced it, because the database pool was closing while its test container was already gone.
- The CI time limit was raised from 25 to 30 minutes. Full test runs on the author's PC took between 18 and 26 minutes, so for test-only and small changes only the new tests may be run locally, and GitHub runs the full suite.
- `GET /admin/breaker-state` answers `CLOSED`, `OPEN` or `HALF_OPEN` for the notification breaker of this instance. An open breaker says `OPEN` until the first send after its cooldown.
- The page starts a fault for 60 seconds. It asks which faults are on every 5 seconds and after each click, and asks for the breaker state every 5 seconds. One open tab sends about 40 requests a minute, of the 100 the app allows.
- To see the breaker open in a demo, the app was started with `ALLOCATA_BREAKER_WINDOWSIZE=2`, so 2 calls fill the window instead of 20.
- Checked for Phase 38: the four faults start and stop through `/api/chaos`; a request from another site got 403 and one without login 401; without the `chaos` profile the page said chaos testing is off; the breaker was seen open and then closed. Known gaps: the UI still has no automated tests and CI does not build it; not every button was clicked in a browser; the countdown of the seconds left and the "half open" state were not seen.
- A column is renamed by expand and contract, one release for each step: add the new column, empty allowed, and write both (`V26`); copy the old values (`V27`); read the new column; stop writing the old one, which now may be empty, and require the new one (`V28`); drop the old column (`V29`). Each version of the app works with the database next to the version just before it, not with older ones.
- The step that stops the old writes is extra to the master plan: without it the version that stops writing could not add events, because the old column did not allow empty values.
- The backfill is one `UPDATE`, which is enough for a small table. A large table would be filled in batches.
- Known gaps of Phase 39: this shows the pattern and does not prove a release without downtime. Two versions of the app were never run at the same time; the tests imitate the version before with SQL. Dropping the column cannot be undone without a backup.
