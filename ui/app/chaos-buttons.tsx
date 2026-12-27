'use client';

import { useEffect, useState } from 'react';

const FAULTS = [
  { fault: 'SLOW_CONSUMER', label: 'Slow consumer' },
  { fault: 'PAUSE_RELAY', label: 'Pause relay' },
  { fault: 'PAUSE_CONSUMER', label: 'Pause consumer' },
  { fault: 'FAIL_NOTIFICATIONS', label: 'Fail notifications' },
];

/** How long a fault started here stays on, unless it is stopped. */
const SECONDS = 60;

type Chaos = 'loading' | 'on' | 'off' | 'unreachable';

/** Buttons that break a part of the app on purpose. */
export function ChaosButtons() {
  const [chaos, setChaos] = useState<Chaos>('loading');
  const [message, setMessage] = useState('');

  // Asks once whether the app was started with the chaos profile.
  useEffect(() => {
    async function ask(): Promise<void> {
      try {
        const response = await fetch('/api/chaos', { cache: 'no-store' });
        if (response.status === 401) {
          window.location.assign('/login');
          return;
        }
        setChaos(response.ok ? 'on' : response.status === 404 ? 'off' : 'unreachable');
      } catch {
        setChaos('unreachable');
      }
    }

    void ask();
  }, []);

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
          The app cannot be reached. Reload the page to try again.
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
        </>
      )}
    </section>
  );
}
