# 2. Send events through a transactional outbox

## Problem
A change is saved in PostgreSQL and the news of it goes to RabbitMQ. These are
two systems with no shared transaction. If the app stops between the two writes,
the change is saved and the news is lost.

## Choice
The event is written to the `outbox_events` table in the same transaction as the
change, so both are saved or neither is. A relay runs every 5 seconds, takes the
waiting rows with `FOR UPDATE SKIP LOCKED`, publishes them and marks them sent. A
failed send waits longer each time and is given up on after 5 tries.

## Other options
- **Change data capture**, which reads the database's own change log and publishes
  from it. It needs no polling, but it is another service to run and watch. It was
  not tried here.
- **Publish straight after saving.** Simpler, but it has the problem above.

## Cost
- An event can wait about 5 seconds before it is sent.
- An event can be sent twice, so the consumer must remember the events it has
  handled (`processed_events`).
- Sent rows are never deleted, so the table only grows.
- A row that was given up on stays `FAILED`; nothing sends it again.
