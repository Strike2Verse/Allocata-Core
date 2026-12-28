'use client';

import { usePolled } from './use-polled';

type BreakerState = { state: 'CLOSED' | 'OPEN' | 'HALF_OPEN' };

const MEANINGS: Record<BreakerState['state'], string> = {
  CLOSED: 'Closed: messages are sent as normal.',
  OPEN: 'Open: too many sends failed, so new ones are refused.',
  HALF_OPEN: 'Half open: one test send is running.',
};

/** The circuit breaker in front of the notification provider. */
export function BreakerStatus() {
  const { data, failed } = usePolled<BreakerState>('/api/breaker-state', 5000);

  return (
    <section>
      <h2>Notification breaker</h2>
      {failed && (
        <p className="error" role="status">
          The state cannot be read now.
        </p>
      )}
      <p role="status">{data ? MEANINGS[data.state] : '-'}</p>
    </section>
  );
}
