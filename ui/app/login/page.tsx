const MESSAGES: Record<string, string> = {
  wrong: 'Wrong email or password.',
  'not-admin': 'Only an admin can use the dashboard.',
  'too-many': 'Too many tries. Wait a minute and try again.',
  unreachable: 'The app cannot be reached. Is it running?',
};

/** A plain HTML form, so logging in needs no script in the browser. */
export default async function LoginPage({ searchParams }: { searchParams: Promise<{ error?: string }> }) {
  const { error } = await searchParams;
  const message = error ? MESSAGES[error] : undefined;

  return (
    <main>
      <h1>Allocata dashboard</h1>
      {message && (
        <p className="error" role="alert">
          {message}
        </p>
      )}
      <form method="post" action="/api/login">
        <label>
          Email
          <input type="email" name="email" autoComplete="username" required />
        </label>
        <label>
          Password
          <input type="password" name="password" autoComplete="current-password" required />
        </label>
        <button type="submit">Log in</button>
      </form>
    </main>
  );
}
