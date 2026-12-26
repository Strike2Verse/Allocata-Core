'use client';

import { usePolled } from './use-polled';

type QueueCounts = { waiting: number; dead_letter: number };

/** The messages in the queues of the whole system. */
export function QueueCounters() {
  const { data, failed } = usePolled<QueueCounts>('/api/queue-counts', 10000);

  return (
    <section>
      <h2>Queues (whole system)</h2>
      {failed && (
        <p className="error" role="status">
          The numbers cannot be read now.
        </p>
      )}
      <dl>
        <dt>Messages waiting</dt>
        <dd>{data?.waiting ?? '-'}</dd>
        <dt>Dead letters</dt>
        <dd>{data?.dead_letter ?? '-'}</dd>
      </dl>
    </section>
  );
}
