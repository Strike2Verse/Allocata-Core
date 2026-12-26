// Server code only.
import { cookies } from 'next/headers';

import { API_URL, SESSION_COOKIE } from './session';

/** Asks the app for one of its admin numbers, adding the token, and passes on the data. */
export async function forwardData(path: string): Promise<Response> {
  const token = (await cookies()).get(SESSION_COOKIE)?.value;
  if (!token) {
    return new Response('Not logged in', { status: 401 });
  }

  let upstream: Response;
  try {
    upstream = await fetch(`${API_URL}${path}`, {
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
