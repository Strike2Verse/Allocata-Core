package com.allocata.core.chaos;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.MessageListenerContainer;
import org.springframework.amqp.rabbit.listener.AbstractMessageListenerContainer;
import org.springframework.amqp.rabbit.listener.RabbitListenerEndpointRegistry;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.allocata.core.queue.OutboxEventConsumer;

/**
 * Stops the event consumer while the {@code PAUSE_CONSUMER} fault is on, and starts it again when the fault ends.
 * The events that arrive in between wait in the RabbitMQ queue. It looks every second, so a fault takes up to about
 * a second to take effect.
 *
 * <p>It only starts a consumer that it stopped itself, so a consumer that is turned off by setting stays off.
 */
@Component
@Profile("chaos")
public class ConsumerPauseJob {

	private static final Logger log = LoggerFactory.getLogger(ConsumerPauseJob.class);

	private final FaultStore faults;
	private final RabbitListenerEndpointRegistry listeners;
	private boolean stoppedByUs;

	public ConsumerPauseJob(FaultStore faults, RabbitListenerEndpointRegistry listeners) {
		this.faults = faults;
		this.listeners = listeners;
	}

	@Scheduled(fixedDelayString = "${allocata.chaos.check-delay:1s}")
	public synchronized void check() {
		MessageListenerContainer consumer = listeners.getListenerContainer(OutboxEventConsumer.LISTENER_ID);
		if (consumer == null) {
			return;
		}
		boolean pause = faults.isOn(FaultType.PAUSE_CONSUMER);
		if (pause && consumer.isRunning()) {
			// Without this the consumer would first handle every message it had already fetched. With it, only the
			// one in hand is finished and the others go back to the queue.
			if (consumer instanceof AbstractMessageListenerContainer container) {
				container.setForceStop(true);
			}
			consumer.stop();
			stoppedByUs = true;
			log.warn("Chaos: the event consumer is stopped");
		}
		else if (!pause && stoppedByUs) {
			consumer.start();
			stoppedByUs = false;
			log.warn("Chaos: the event consumer is started again");
		}
	}
}
