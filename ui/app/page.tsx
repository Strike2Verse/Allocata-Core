import { cookies } from 'next/headers';
import { redirect } from 'next/navigation';

import { SESSION_COOKIE } from '../lib/session';

/** The dashboard. The live events and the numbers come in the next steps. */
export default async function DashboardPage() {
  if (!(await cookies()).has(SESSION_COOKIE)) {
    redirect('/login');
  }

  return (
    <main>
      <h1>Allocata dashboard</h1>
      <p>You are logged in.</p>
      <form method="post" action="/api/logout">
        <button type="submit">Log out</button>
      </form>
    </main>
  );
}
