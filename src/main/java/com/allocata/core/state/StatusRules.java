package com.allocata.core.state;

import java.util.Map;
import java.util.Set;

import com.allocata.core.event.EventStatus;
import com.allocata.core.hold.HoldStatus;
import com.allocata.core.order.OrderStatus;
import com.allocata.core.seat.SeatStatus;

/**
 * Every allowed status change of events, seats, holds and orders. A change that is not listed
 * here is refused. A status with no entry is final.
 */
public final class StatusRules {

	private static final Map<Enum<?>, Set<Enum<?>>> ALLOWED = Map.of(
			EventStatus.DRAFT, Set.of(EventStatus.ON_SALE),
			EventStatus.ON_SALE, Set.of(EventStatus.CLOSED),
			SeatStatus.AVAILABLE, Set.of(SeatStatus.HELD),
			SeatStatus.HELD, Set.of(SeatStatus.SOLD, SeatStatus.AVAILABLE),
			HoldStatus.ACTIVE, Set.of(HoldStatus.EXPIRED, HoldStatus.RELEASED, HoldStatus.CONVERTED),
			OrderStatus.PENDING, Set.of(OrderStatus.PAID, OrderStatus.CANCELLED));

	private StatusRules() {
	}

	/**
	 * Returns the new status if the change is allowed, so an entity can write
	 * {@code status = StatusRules.change(status, next)}.
	 *
	 * @throws IllegalStateException if the change is not allowed
	 */
	public static <S extends Enum<S>> S change(S from, S to) {
		if (!ALLOWED.getOrDefault(from, Set.of()).contains(to)) {
			throw new IllegalStateException(
					from.getDeclaringClass().getSimpleName() + " cannot change from " + from + " to " + to);
		}
		return to;
	}
}
