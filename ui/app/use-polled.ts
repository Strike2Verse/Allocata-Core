'use client';

import { useEffect, useState } from 'react';

/**
 * Asks an address again and again and keeps the last answer. The next question is asked only after
 * this one is answered, so they never pile up. The app limits requests, so do not ask too often.
 */
export function usePolled<T>(url: string, everyMs: number): { data: T | null; failed: boolean } {
  const [data, setData] = useState<T | null>(null);
  const [failed, setFailed] = useState(false);

  useEffect(() => {
    let stopped = false;
    let next: ReturnType<typeof setTimeout>;

    async function ask(): Promise<void> {
      try {
        const response = await fetch(url, { cache: 'no-store' });
        if (response.status === 401) {
          window.location.assign('/login');
          return;
        }
        if (!response.ok) {
          throw new Error(`HTTP ${response.status}`);
        }
        const answer = (await response.json()) as T;
        if (!stopped) {
          setData(answer);
          setFailed(false);
        }
      } catch {
        if (!stopped) {
          setFailed(true);
        }
      }
      if (!stopped) {
        next = setTimeout(ask, everyMs);
      }
    }

    void ask();
    return () => {
      stopped = true;
      clearTimeout(next);
    };
  }, [url, everyMs]);

  return { data, failed };
}
