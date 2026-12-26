// Server code only. The browser never sees the token: it is kept in an HttpOnly cookie,
// which page scripts cannot read.

export const SESSION_COOKIE = 'allocata_token';

/** Where the Java app is. Set ALLOCATA_API_URL to use another address. */
export const API_URL = process.env.ALLOCATA_API_URL ?? 'http://localhost:8080';

/**
 * The role written in the token. This only decides what the page shows: the token is not
 * verified here. The Java app checks it on every call and is the one that protects the data.
 */
export function roleOf(token: string): string | null {
  try {
    const claims = JSON.parse(Buffer.from(token.split('.')[1], 'base64url').toString('utf8'));
    return typeof claims.role === 'string' ? claims.role : null;
  } catch {
    return null;
  }
}
