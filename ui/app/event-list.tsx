'use client';

import { useEffect, useState } from 'react';

import { LiveEvent, readEvents } from '../lib/sse';

/** How many events the page keeps. */
const MOST_SHOWN = 50;

/** How long to wait before connecting again. */
const RETRY_MS = 3000;

/** The live events of the admin's tenant, newest first. */
export function EventList() {
  const [events, setEvents] = useState<LiveEvent[]>([]);
  const [connected, setConnected] = useState(false);

  useEffect(() => {
    const stop = new AbortController();

    async function readStream(): Promise<void> {
      const response = await fetch('/api/events', { signal: stop.signal, cache: 'no-store' });
      if (response.status === 401) {
        // The login ended.
        window.location.assign('/login');
        stop.abort();
        return;
      }
      if (!response.ok || !response.body) {
        return;
      }
      setConnected(true);
      const reader = response.body.pipeThrough(new TextDecoderStream()).getReader();
      let text = '';
      for (;;) {
        const { value, done } = await reader.read();
        if (done) {
          return;
        }
        const read = readEvents(text + value);
        text = read.rest;
        if (read.events.length > 0) {
          setEvents((shown) => addNew(shown, read.events));
        }
      }
    }

    // The app ends a stream after a while, and it can restart, so keep connecting.
    async function keepConnected(): Promise<void> {
      while (!stop.signal.aborted) {
        try {
          await readStream();
        } catch {
          // The connection broke, or the page is closing.
        }
        if (!stop.signal.aborted) {
          setConnected(false);
          await new Promise((resume) => setTimeout(resume, RETRY_MS));
        }
      }
    }

    void keepConnected();
    return () => stop.abort();
  }, []);

  return (
    <section>
      <h2>Live events</h2>
      <p role="status">{connected ? 'Connected' : 'Connecting...'}</p>
      {events.length === 0 ? (
        <p>No events yet.</p>
      ) : (
        <table>
          <thead>
            <tr>
              <th>Time</th>
              <th>Type</th>
              <th>Correlation id</th>
            </tr>
          </thead>
          <tbody>
            {events.map((event, index) => (
              <tr key={event.event_id ?? `${event.time}-${index}`}>
                <td>{new Date(event.time).toLocaleTimeString()}</td>
                <td>{event.type}</td>
                <td>{event.correlation_id ?? '-'}</td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
    </section>
  );
}

/** Puts new events on top. An event can be sent twice, so one that is shown already is left out. */
function addNew(shown: LiveEvent[], arrived: LiveEvent[]): LiveEvent[] {
  const known = new Set(shown.map((event) => event.event_id));
  const fresh = arrived.filter((event) => event.event_id === null || !known.has(event.event_id));
  return [...fresh.reverse(), ...shown].slice(0, MOST_SHOWN);
}
