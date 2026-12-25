package com.allocata.core.charge;

import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonProperty;

import jakarta.validation.constraints.NotNull;

/** The body of {@code POST /ledger/charges}. The buyer and tenant come from the login token. */
public record ChargeRequest(@NotNull @JsonProperty("order_id") UUID orderId) {
}
