'use client';

import { useEffect, useState } from 'react';

type SeatCounts = { free_seats: number; active_holds: number };

/** How often the numbers are asked for. The app limits requests, so not too often. */
const EVERY_MS = 5000;

/** The free seats and active holds of the admin's tenant. */
export function SeatCounters() {
  const [counts, setCounts] = useState<SeatCounts | null>(null);
  const [failed, setFailed] = useState(false);

  useEffect(() => {
    let stopped = false;
    let next: ReturnType<typeof setTimeout>;

    // The next question is asked only after this one is answered, so they never pile up.
    async function ask(): Promise<void> {
      try {
        const response = await fetch('/api/seat-counts', { cache: 'no-store' });
        if (response.status === 401) {
          window.location.assign('/login');
          return;
        }
        if (!response.ok) {
          throw new Error(`HTTP ${response.status}`);
        }
        const answer = (await response.json()) as SeatCounts;
        if (!stopped) {
          setCounts(answer);
          setFailed(false);
        }
      } catch {
        if (!stopped) {
          setFailed(true);
        }
      }
      if (!stopped) {
        next = setTimeout(ask, EVERY_MS);
      }
    }

    void ask();
    return () => {
      stopped = true;
      clearTimeout(next);
    };
  }, []);

  return (
    <section>
      <h2>Seats</h2>
      {failed && (
        <p className="error" role="status">
          The numbers cannot be read now.
        </p>
      )}
      <dl>
        <dt>Free seats on sale</dt>
        <dd>{counts?.free_seats ?? '-'}</dd>
        <dt>Active holds</dt>
        <dd>{counts?.active_holds ?? '-'}</dd>
      </dl>
    </section>
  );
}
