import { cookies } from 'next/headers';
import { redirect } from 'next/navigation';

import { SESSION_COOKIE } from '../lib/session';
import { BreakerStatus } from './breaker-state';
import { ChaosButtons } from './chaos-buttons';
import { EventList } from './event-list';
import { QueueCounters } from './queue-counters';
import { SeatCounters } from './seat-counters';

/** The dashboard. */
export default async function DashboardPage() {
  if (!(await cookies()).has(SESSION_COOKIE)) {
    redirect('/login');
  }

  return (
    <main>
      <h1>Allocata dashboard</h1>
      <form method="post" action="/api/logout">
        <button type="submit">Log out</button>
      </form>
      <SeatCounters />
      <QueueCounters />
      <BreakerStatus />
      <ChaosButtons />
      <EventList />
    </main>
  );
}
