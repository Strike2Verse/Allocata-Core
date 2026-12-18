# Speed test

`contention-burst.js` sends 1000 hold requests from 1000 different buyers for 5 seats at the same
moment, and checks that exactly 5 of them win.

## Run it
1. Start the stack on an empty database: `docker compose down -v`, then `docker compose up -d`.
2. Start the app with the `bench` profile and the rate limits raised, because every request comes
   from one IP address (PowerShell):
   ```powershell
   $env:RATE_LIMIT_REQUESTS = "100000"; $env:RATE_LIMIT_LOGIN_REQUESTS = "100000"
   .\mvnw spring-boot:run "-Dspring-boot.run.profiles=bench"
   ```
3. Run k6 from its Docker image (it is not installed on the machine):
   ```sh
   docker run --rm -i -e BASE_URL=http://host.docker.internal:8080 -v ./bench:/bench grafana/k6 run /bench/contention-burst.js
   ```

Each seat can be won once, so a second run needs a fresh database (step 1 again).

## The pass rules
They are k6 thresholds in the script, so k6 prints each one as passed or failed and ends with a
non-zero exit code if one is broken:

| Rule | Why |
|------|-----|
| exactly 5 answers are 201 | one winner per seat |
| exactly 995 answers are `SEATS_SOLD_OUT` (422) | everyone else is told the seat is taken |
| no other answer (no 500) | `unexpected_answers` stays 0 |
| the seat list shows 5 seats `HELD` after the run | the API agrees with the answers |
| every answer body has the expected shape | `checks` rate is 1 |
| hold requests failed under 1% | a 201 and a 422 are not failures |
| p95 of hold requests under 150 ms | 95 in 100 finish within 150 ms |

## Check the data after the run
k6 reads the seats through the API. These two commands look at the database and Redis directly:
```sh
docker exec allocata-postgres psql -U allocata -d allocata -c "select status, count(*) from seat_holds group by status;"
docker exec allocata-redis redis-cli --scan --pattern "allocata:tenant:*:free_seats"
```
Expected: 5 holds with status `ACTIVE`, and no key from Redis. Redis removes a set when its last
seat is taken, so no key means no free seat is left.
Use your own values if you changed `POSTGRES_USER` or `POSTGRES_DB` in `.env`.
