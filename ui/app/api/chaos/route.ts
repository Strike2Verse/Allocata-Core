import { cookies } from 'next/headers';
import { NextRequest } from 'next/server';

import { forwardData } from '../../../lib/forward';
import { API_URL, SESSION_COOKIE } from '../../../lib/session';

/** The faults that are on. The app answers 404 when it runs without the chaos profile. */
export async function GET(): Promise<Response> {
  return forwardData('/chaos/fault');
}

/** Starts a fault, or stops it with 0 seconds. */
export async function POST(request: NextRequest): Promise<Response> {
  // A page on another site must not be able to break the app through this browser.
  const origin = request.headers.get('origin');
  if (origin !== null && new URL(origin).host !== request.headers.get('host')) {
    return new Response('Forbidden', { status: 403 });
  }

  const token = (await cookies()).get(SESSION_COOKIE)?.value;
  if (!token) {
    return new Response('Not logged in', { status: 401 });
  }

  let upstream: Response;
  try {
    upstream = await fetch(`${API_URL}/chaos/fault`, {
      method: 'POST',
      headers: { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' },
      // The app checks the fault and the seconds.
      body: await request.text(),
      cache: 'no-store',
    });
  } catch {
    return new Response('The app cannot be reached', { status: 502 });
  }
  return new Response(null, { status: upstream.status });
}
