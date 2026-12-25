package com.allocata.core.charge;

import java.time.Instant;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonProperty;

/** A charge as the API shows it. The idempotency key and the ledger ids stay inside. */
public record ChargeResponse(
		UUID id,
		@JsonProperty("order_id") UUID orderId,
		@JsonProperty("amount_cents") int amountCents,
		@JsonProperty("created_at") Instant createdAt) {

	static ChargeResponse from(Charge charge) {
		return new ChargeResponse(charge.getId(), charge.getOrderId(), charge.getAmountCents(),
				charge.getCreatedAt());
	}
}
