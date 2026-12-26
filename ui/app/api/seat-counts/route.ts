import { cookies } from 'next/headers';

import { API_URL, SESSION_COOKIE } from '../../../lib/session';

/** Passes the seat counts of the app on to the browser, adding the token on the server. */
export async function GET(): Promise<Response> {
  const token = (await cookies()).get(SESSION_COOKIE)?.value;
  if (!token) {
    return new Response('Not logged in', { status: 401 });
  }

  let upstream: Response;
  try {
    upstream = await fetch(`${API_URL}/admin/seat-counts`, {
      headers: { Authorization: `Bearer ${token}` },
      cache: 'no-store',
    });
  } catch {
    return new Response('The app cannot be reached', { status: 502 });
  }
  if (!upstream.ok) {
    return new Response(null, { status: upstream.status });
  }

  const { data } = await upstream.json();
  return Response.json(data);
}
