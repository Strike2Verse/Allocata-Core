# 4. Use RabbitMQ as the message broker

## Problem
Work such as promoting the next buyer on the waitlist should happen outside the
request that caused it, be tried again when it fails, and not be lost.

## Choice
RabbitMQ, with durable queues. The relay publishes to one topic exchange and
waits for RabbitMQ to confirm. A consumer in the same app reads one queue. A
failing message is tried 5 times with growing waits (1, 2, 4 and 8 seconds) and
then moved to a dead-letter queue.

## Other options
- **Kafka**, which keeps messages so they can be read again. This project does not
  need to replay them.
- **Calling the code directly, with no broker.** Fewer parts, but a slow or failing
  step would hold up the request.

No other broker was tried here.

## Cost
- One more service to run.
- A read message is gone, so old events cannot be replayed.
- Nothing sends dead letters again; a person has to look at them.
- The claim window of the waitlist is a time in the database, not a delayed
  message, because a delayed message could not be cancelled.
