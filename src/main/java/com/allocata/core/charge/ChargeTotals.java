package com.allocata.core.charge;

/** How many charges there are and what they add up to, in cents. */
public record ChargeTotals(long count, long sumCents) {
}
