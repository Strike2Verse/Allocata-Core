/** One event, as the app sends it on the stream. */
export type LiveEvent = {
  type: string;
  event_id: string | null;
  time: string;
  correlation_id: string | null;
};

/**
 * Reads the complete messages from the text of a Server-Sent Events stream. A message ends with an
 * empty line. What is left after the last empty line is not complete yet and is returned as rest,
 * to be put in front of the next piece of text. Comment lines, like the heartbeat, have no data and
 * give no event.
 */
export function readEvents(text: string): { events: LiveEvent[]; rest: string } {
  const blocks = text.split('\n\n');
  const rest = blocks.pop() ?? '';
  const events: LiveEvent[] = [];
  for (const block of blocks) {
    const data = block
      .split('\n')
      .filter((line) => line.startsWith('data:'))
      .map((line) => line.slice('data:'.length))
      .join('\n');
    if (data) {
      events.push(JSON.parse(data) as LiveEvent);
    }
  }
  return { events, rest };
}
