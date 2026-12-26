import { cookies } from 'next/headers';
import { NextRequest } from 'next/server';

import { API_URL, SESSION_COOKIE } from '../../../lib/session';

/**
 * Passes the app's live event stream on to the browser. The browser sends only its cookie, and the
 * token is added here, on the server.
 */
export async function GET(request: NextRequest): Promise<Response> {
  const token = (await cookies()).get(SESSION_COOKIE)?.value;
  if (!token) {
    return new Response('Not logged in', { status: 401 });
  }

  let upstream: Response;
  try {
    upstream = await fetch(`${API_URL}/telemetry/events`, {
      headers: { Authorization: `Bearer ${token}`, Accept: 'text/event-stream' },
      cache: 'no-store',
      // When the browser leaves, the connection to the app is closed too.
      signal: request.signal,
    });
  } catch {
    return new Response('The app cannot be reached', { status: 502 });
  }
  if (!upstream.ok) {
    return new Response(null, { status: upstream.status });
  }

  return new Response(upstream.body, {
    headers: {
      'Content-Type': 'text/event-stream',
      // no-transform: compressing the stream would hold events back until there are many of them.
      'Cache-Control': 'no-cache, no-transform',
    },
  });
}
