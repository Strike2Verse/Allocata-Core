import { NextRequest, NextResponse } from 'next/server';

import { API_URL, roleOf, SESSION_COOKIE } from '../../../lib/session';

/** A redirect with a relative address, so it stays on whatever host the browser used. */
function goTo(path: string): NextResponse {
  return new NextResponse(null, { status: 303, headers: { Location: path } });
}

/** Takes the login form, asks the Java app for a token and keeps it in the cookie. */
export async function POST(request: NextRequest): Promise<NextResponse> {
  // A form on another site must not be able to log this browser in.
  const origin = request.headers.get('origin');
  if (origin !== null && new URL(origin).host !== request.headers.get('host')) {
    return new NextResponse('Forbidden', { status: 403 });
  }

  const form = await request.formData();
  let response: Response;
  try {
    response = await fetch(`${API_URL}/auth/login`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ email: form.get('email'), password: form.get('password') }),
      cache: 'no-store',
    });
  } catch {
    return goTo('/login?error=unreachable');
  }

  if (response.status === 429) {
    return goTo('/login?error=too-many');
  }
  if (!response.ok) {
    return goTo('/login?error=wrong');
  }

  const { data } = await response.json();
  if (roleOf(data.access_token) !== 'ADMIN') {
    return goTo('/login?error=not-admin');
  }

  const loggedIn = goTo('/');
  loggedIn.cookies.set(SESSION_COOKIE, data.access_token, {
    httpOnly: true,
    sameSite: 'strict',
    // A laptop serves the page over plain http.
    secure: request.nextUrl.protocol === 'https:',
    path: '/',
    maxAge: data.expires_in,
  });
  return loggedIn;
}
