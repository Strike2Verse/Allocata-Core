package com.allocata.core.stats;

import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.QueueInformation;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import com.allocata.core.api.ApiException;
import com.allocata.core.api.ApiResponse;
import com.allocata.core.api.ErrorCode;
import com.allocata.core.api.RequestIds;
import com.allocata.core.queue.RabbitTopologyConfig;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;

/** Numbers for the dashboard. Under {@code /admin}, so only admins get here. */
@RestController
@Tag(name = "Telemetry")
public class QueueCountsController {

	private final AmqpAdmin rabbit;

	public QueueCountsController(AmqpAdmin rabbit) {
		this.rabbit = rabbit;
	}

	@Operation(summary = "Count the messages in the queues",
			description = "Admins only. The messages waiting in the events queue and in the dead-letter queue. The "
					+ "numbers are for the whole system, not one tenant.")
	@GetMapping("/admin/queue-counts")
	public ApiResponse<QueueCountsResponse> queueCounts(HttpServletRequest http) {
		return ApiResponse.ok(new QueueCountsResponse(messagesIn(RabbitTopologyConfig.QUEUE),
				messagesIn(RabbitTopologyConfig.DEAD_LETTER_QUEUE)), RequestIds.traceId(http));
	}

	private long messagesIn(String queue) {
		QueueInformation information = rabbit.getQueueInfo(queue);
		// Null means RabbitMQ has no such queue. Saying 0 would hide that.
		if (information == null) {
			throw new ApiException(ErrorCode.INTERNAL_ERROR, "The queue cannot be read");
		}
		return information.getMessageCount();
	}
}
