package com.allocata.core.order;

import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonProperty;

import jakarta.validation.constraints.NotNull;

/** The body of {@code POST /orders}. The buyer and tenant come from the login token. */
public record CheckoutRequest(@NotNull @JsonProperty("hold_id") UUID holdId) {
}
