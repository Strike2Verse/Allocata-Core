// Speed test for Phase 20: 1000 different buyers go for 5 seats at the same moment.
//
// Data: start the app with the "bench" profile on an empty database (see BenchSeedRunner). It makes
// one event on sale with 5 seats and 1000 fake buyers. Raise the rate limits first, because every
// request here comes from one IP address (RATE_LIMIT_REQUESTS and RATE_LIMIT_LOGIN_REQUESTS).
//
// Run (from the project folder, with k6 from its Docker image):
//   docker run --rm -i -e BASE_URL=http://host.docker.internal:8080 -v ./bench:/bench grafana/k6 run /bench/contention-burst.js
//
// Each seat can be won once, so a second run needs a fresh database.

import http from 'k6/http';
import exec from 'k6/execution';
import { check, fail } from 'k6';
import { Counter } from 'k6/metrics';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
const BUYERS = 1000;
const PASSWORD = 'bench-password'; // the fake password of BenchSeedRunner
const EVENT_NAME = 'Bench Burst Night';
const JSON_HEADERS = { 'Content-Type': 'application/json' };

// A 201 (hold made) and a 422 (seat taken) are both correct answers for a hold request, so k6 must
// not count them as failed requests. Anything else, for example a 500, is a failure.
const HOLD_ANSWERS = http.expectedStatuses(201, 422);

// What happened to each request, counted by kind.
const holdsCreated = new Counter('holds_created');
const seatsSoldOut = new Counter('seats_sold_out');
const unexpected = new Counter('unexpected_answers');
const seatsHeld = new Counter('seats_held_after'); // counted once, after the burst, from the seat list

export const options = {
  // The setup logs in 1000 buyers, which takes a while because passwords are checked slowly on purpose.
  setupTimeout: '300s',
  // The pass rules. If one is broken, k6 prints it as failed and ends with a non-zero exit code.
  thresholds: {
    holds_created: ['count==5'], // exactly one winner per seat
    seats_sold_out: ['count==995'], // everyone else is told the seat is taken
    unexpected_answers: ['count==0'], // so no 500 and no other surprise
    seats_held_after: ['count==5'], // the seat list agrees: 5 seats HELD
    checks: ['rate==1'], // every body had the expected shape
    'http_req_failed{name:hold}': ['rate<0.01'], // hold requests only; the logins are not part of the speed
    'http_req_duration{name:hold}': ['p(95)<150'], // 95 in 100 hold requests finish in under 150 ms
  },
  scenarios: {
    burst: {
      executor: 'shared-iterations', // 1000 requests shared by 100 virtual users, one per buyer
      vus: 100,
      iterations: BUYERS,
      maxDuration: '15s',
    },
  },
};

function login(email) {
  return http.post(`${BASE_URL}/auth/login`, JSON.stringify({ email, password: PASSWORD }), {
    headers: JSON_HEADERS,
    tags: { name: 'login' },
  });
}

// Runs once before the burst: finds the event and its seats, and logs in all buyers.
export function setup() {
  const first = login('bench-buyer1@example.com');
  if (first.status !== 200) {
    fail(`login failed with ${first.status}. Is the app running with the bench profile?`);
  }
  const auth = { Authorization: `Bearer ${first.json('data.access_token')}` };

  const events = http.get(`${BASE_URL}/events?size=100`, { headers: auth }).json('data.items');
  const event = events.find((e) => e.name === EVENT_NAME);
  if (!event) {
    fail(`event "${EVENT_NAME}" not found. Was the database empty when the app started?`);
  }
  const seats = http.get(`${BASE_URL}/events/${event.id}/seats`, { headers: auth }).json('data.items');
  if (seats.length !== 5) {
    fail(`expected 5 seats, found ${seats.length}`);
  }

  // Log in the buyers 50 at a time, so the setup is quick.
  const tokens = [];
  for (let start = 1; start <= BUYERS; start += 50) {
    const requests = [];
    for (let n = start; n < start + 50 && n <= BUYERS; n++) {
      requests.push([
        'POST',
        `${BASE_URL}/auth/login`,
        JSON.stringify({ email: `bench-buyer${n}@example.com`, password: PASSWORD }),
        { headers: JSON_HEADERS, tags: { name: 'login' } },
      ]);
    }
    for (const response of http.batch(requests)) {
      if (response.status !== 200) {
        fail(`a login failed with ${response.status}. Are the rate limits raised?`);
      }
      tokens.push(response.json('data.access_token'));
    }
  }

  return {
    eventId: event.id,
    seatIds: seats.map((s) => s.id),
    tokens,
    runId: Date.now(), // makes the Idempotency-Keys different on every run
  };
}

// One buyer, one request. Buyer number i asks for seat i modulo 5.
export default function (data) {
  const i = exec.scenario.iterationInTest;
  const response = http.post(
    `${BASE_URL}/events/${data.eventId}/holds`,
    JSON.stringify({ seat_id: data.seatIds[i % data.seatIds.length] }),
    {
      headers: {
        ...JSON_HEADERS,
        Authorization: `Bearer ${data.tokens[i]}`,
        'Idempotency-Key': `bench-${data.runId}-${i}`,
      },
      tags: { name: 'hold' },
      responseCallback: HOLD_ANSWERS,
    },
  );

  if (response.status === 201) {
    holdsCreated.add(1);
    check(response, { 'hold is ACTIVE': (r) => r.json('data.status') === 'ACTIVE' });
  } else if (response.status === 422) {
    seatsSoldOut.add(1);
    check(response, { 'refusal is SEATS_SOLD_OUT': (r) => r.json('error.code') === 'SEATS_SOLD_OUT' });
  } else {
    unexpected.add(1);
  }
}

// Runs once after the burst: asks the API for the seats and counts the ones that are HELD.
export function teardown(data) {
  const auth = { Authorization: `Bearer ${data.tokens[0]}` };
  const seats = http
    .get(`${BASE_URL}/events/${data.eventId}/seats`, { headers: auth, tags: { name: 'seats-after' } })
    .json('data.items');
  seatsHeld.add(seats.filter((s) => s.status === 'HELD').length);
}
