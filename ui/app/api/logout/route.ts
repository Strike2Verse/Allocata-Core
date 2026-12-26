import { NextResponse } from 'next/server';

import { SESSION_COOKIE } from '../../../lib/session';

/** Forgets the token. It stays valid until it expires, because the app keeps no list of logins. */
export async function POST(): Promise<NextResponse> {
  const response = new NextResponse(null, { status: 303, headers: { Location: '/login' } });
  response.cookies.delete(SESSION_COOKIE);
  return response;
}
