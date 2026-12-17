package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.allocata.core.event.Event;
import com.allocata.core.event.EventStatus;
import com.allocata.core.hold.HoldStatus;
import com.allocata.core.hold.SeatHold;
import com.allocata.core.order.Order;
import com.allocata.core.order.OrderStatus;
import com.allocata.core.seat.Seat;
import com.allocata.core.seat.SeatStatus;
import com.allocata.core.state.StatusRules;

/** The allowed status changes, and that every other change is refused. No database needed. */
class StatusRulesTest {

	@Test
	void onlyTheListedEventChangesAreAllowed() {
		assertOnlyAllowed(EventStatus.class, List.of("DRAFT>ON_SALE", "ON_SALE>CLOSED"));
	}

	@Test
	void onlyTheListedSeatChangesAreAllowed() {
		assertOnlyAllowed(SeatStatus.class, List.of("AVAILABLE>HELD", "HELD>SOLD", "HELD>AVAILABLE"));
	}

	@Test
	void onlyTheListedHoldChangesAreAllowed() {
		assertOnlyAllowed(HoldStatus.class, List.of("ACTIVE>EXPIRED", "ACTIVE>RELEASED", "ACTIVE>CONVERTED"));
	}

	@Test
	void onlyTheListedOrderChangesAreAllowed() {
		assertOnlyAllowed(OrderStatus.class, List.of("PENDING>PAID", "PENDING>CANCELLED"));
	}

	@Test
	void theEntitiesFollowTheRules() {
		Event event = new Event(UUID.randomUUID(), "Test Show", "Test Hall", Instant.now());
		assertThatThrownBy(event::close).isInstanceOf(IllegalStateException.class);
		event.putOnSale();
		event.close();
		assertThatThrownBy(event::putOnSale).isInstanceOf(IllegalStateException.class);

		Seat seat = new Seat(UUID.randomUUID(), UUID.randomUUID(), "A1", 5000);
		assertThatThrownBy(seat::sell).isInstanceOf(IllegalStateException.class);
		seat.hold();
		seat.sell();
		assertThatThrownBy(seat::free).isInstanceOf(IllegalStateException.class);
		assertThat(seat.getStatus()).isEqualTo(SeatStatus.SOLD);

		SeatHold hold = new SeatHold(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), Instant.now());
		hold.convert();
		assertThatThrownBy(hold::expire).isInstanceOf(IllegalStateException.class);
		assertThatThrownBy(hold::release).isInstanceOf(IllegalStateException.class);

		Order order = new Order(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), 5000);
		order.pay();
		assertThatThrownBy(order::cancel).isInstanceOf(IllegalStateException.class);
	}

	// Helpers

	/** Tries every pair of statuses, including a status to itself. */
	private static <S extends Enum<S>> void assertOnlyAllowed(Class<S> type, List<String> allowed) {
		for (S from : type.getEnumConstants()) {
			for (S to : type.getEnumConstants()) {
				if (allowed.contains(from + ">" + to)) {
					assertThat(StatusRules.change(from, to)).isEqualTo(to);
				}
				else {
					assertThatThrownBy(() -> StatusRules.change(from, to))
							.as(from + " to " + to)
							.isInstanceOf(IllegalStateException.class);
				}
			}
		}
	}
}
