'use client';

import { usePolled } from './use-polled';

type SeatCounts = { free_seats: number; active_holds: number };

/** The free seats and active holds of the admin's tenant. */
export function SeatCounters() {
  const { data, failed } = usePolled<SeatCounts>('/api/seat-counts', 5000);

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
        <dd>{data?.free_seats ?? '-'}</dd>
        <dt>Active holds</dt>
        <dd>{data?.active_holds ?? '-'}</dd>
      </dl>
    </section>
  );
}
