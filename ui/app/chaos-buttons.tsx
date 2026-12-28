'use client';

import { useCallback, useEffect, useState } from 'react';

const FAULTS = [
  { fault: 'SLOW_CONSUMER', label: 'Slow consumer' },
  { fault: 'PAUSE_RELAY', label: 'Pause relay' },
  { fault: 'PAUSE_CONSUMER', label: 'Pause consumer' },
  { fault: 'FAIL_NOTIFICATIONS', label: 'Fail notifications' },
];

/** How long a fault started here stays on, unless it is stopped. */
const SECONDS = 60;

/** How often the page asks which faults are on. The app limits requests, so not too often. */
const ASK_EVERY_MS = 5000;

type Chaos = 'loading' | 'on' | 'off' | 'unreachable';

type ActiveFault = { fault: string; ends_at: string };

/** Buttons that break a part of the app on purpose. */
export function ChaosButtons() {
  const [chaos, setChaos] = useState<Chaos>('loading');
  const [message, setMessage] = useState('');

  const [active, setActive] = useState<ActiveFault[]>([]);
  const [now, setNow] = useState(() => Date.now());

  // Also tells whether the app was started with the chaos profile: without it the answer is 404.
  const refresh = useCallback(async (): Promise<void> => {
    try {
      const response = await fetch('/api/chaos', { cache: 'no-store' });
      if (response.status === 401) {
        window.location.assign('/login');
        return;
      }
      if (response.ok) {
        setActive((await response.json()) as ActiveFault[]);
        setChaos('on');
      } else {
        setChaos(response.status === 404 ? 'off' : 'unreachable');
      }
    } catch {
      setChaos('unreachable');
    }
  }, []);

  // Asks again and again, the next time only after the last answer, so questions never pile up.
  useEffect(() => {
    let stopped = false;
    let next: ReturnType<typeof setTimeout>;

    async function ask(): Promise<void> {
      await refresh();
      if (!stopped) {
        next = setTimeout(ask, ASK_EVERY_MS);
      }
    }

    void ask();
    return () => {
      stopped = true;
      clearTimeout(next);
    };
  }, [refresh]);

  // Counts the seconds down between two questions.
  useEffect(() => {
    const tick = setInterval(() => setNow(Date.now()), 1000);
    return () => clearInterval(tick);
  }, []);

  const running = active
    .map(({ fault, ends_at }) => ({
      fault,
      label: FAULTS.find((known) => known.fault === fault)?.label ?? fault,
      secondsLeft: Math.ceil((Date.parse(ends_at) - now) / 1000),
    }))
    .filter(({ secondsLeft }) => secondsLeft > 0);

  async function send(fault: string, label: string, seconds: number): Promise<void> {
    try {
      const response = await fetch('/api/chaos', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ fault, seconds }),
      });
      if (response.status === 401) {
        window.location.assign('/login');
        return;
      }
      if (!response.ok) {
        throw new Error(`HTTP ${response.status}`);
      }
      setMessage(seconds === 0 ? `${label}: stopped.` : `${label}: started for ${seconds} seconds.`);
      setNow(Date.now());
      await refresh();
    } catch {
      setMessage(`${label}: that did not work.`);
    }
  }

  return (
    <section>
      <h2>Chaos (whole system)</h2>
      {chaos === 'off' && <p>Chaos testing is off. Start the app with the chaos profile to use it.</p>}
      {chaos === 'unreachable' && (
        <p className="error" role="status">
          The app cannot be reached.
        </p>
      )}
      {chaos === 'on' && (
        <>
          <table>
            <tbody>
              {FAULTS.map(({ fault, label }) => (
                <tr key={fault}>
                  <th scope="row">{label}</th>
                  <td>
                    <button type="button" onClick={() => send(fault, label, SECONDS)}>
                      Start
                    </button>{' '}
                    <button type="button" onClick={() => send(fault, label, 0)}>
                      Stop
                    </button>
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
          <p role="status">{message}</p>
          <h3>Faults that are on</h3>
          {running.length === 0 ? (
            <p>None.</p>
          ) : (
            <ul>
              {running.map(({ fault, label, secondsLeft }) => (
                <li key={fault}>
                  {label}: {secondsLeft} seconds left
                </li>
              ))}
            </ul>
          )}
        </>
      )}
    </section>
  );
}
