package com.allocata.core.chaos;

/** The faults that can be switched on. Each one is made to work in a later step. */
public enum FaultType {
	/** The consumer waits before it handles an event. */
	SLOW_CONSUMER,
	/** The outbox relay sends nothing. */
	PAUSE_RELAY,
	/** The consumer takes nothing from the queue. */
	PAUSE_CONSUMER,
	/** The fake notification provider fails. */
	FAIL_NOTIFICATIONS
}
