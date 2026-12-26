package com.allocata.core.chaos;

/**
 * The body of {@code POST /chaos/fault}.
 *
 * @param fault   the fault to switch
 * @param seconds how long it stays on, or 0 to switch it off
 */
public record FaultRequest(FaultType fault, Integer seconds) {
}
