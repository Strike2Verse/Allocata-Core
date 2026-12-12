package com.allocata.core.hold;

import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.RedisOperations;
import org.springframework.data.redis.core.SessionCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import com.allocata.core.event.Event;
import com.allocata.core.event.EventRepository;
import com.allocata.core.event.EventStatus;
import com.allocata.core.seat.Seat;
import com.allocata.core.seat.SeatRepository;
import com.allocata.core.seat.SeatStatus;

/**
 * Copies the free seats of every event on sale from the database into Redis when the app
 * starts. The database is the record; the sets are rebuilt from it each time. It runs after
 * the demo seed, and if Redis cannot be reached the app does not start.
 *
 * <p>The copy is made only at startup, so a seat added later is not in Redis until a restart.
 */
@Component
@Order(2)
public class FreeSeatLoader implements ApplicationRunner {

	private static final Logger log = LoggerFactory.getLogger(FreeSeatLoader.class);

	private final EventRepository events;
	private final SeatRepository seats;
	private final StringRedisTemplate redis;

	public FreeSeatLoader(EventRepository events, SeatRepository seats, StringRedisTemplate redis) {
		this.events = events;
		this.seats = seats;
		this.redis = redis;
	}

	@Override
	public void run(ApplicationArguments args) {
		List<Event> onSale = events.findByStatus(EventStatus.ON_SALE);
		for (Event event : onSale) {
			List<String> freeSeatIds = seats
					.findByTenantIdAndEventIdAndStatus(event.getTenantId(), event.getId(), SeatStatus.AVAILABLE)
					.stream()
					.map(Seat::getId)
					.map(Object::toString)
					.toList();
			replace(FreeSeatKeys.forEvent(event.getTenantId(), event.getId()), freeSeatIds);
		}
		log.info("Loaded the free seats of {} events into Redis", onSale.size());
	}

	/**
	 * Swaps the whole set in one Redis transaction, so no reader sees it half filled and no
	 * old id stays behind. An event with no free seats ends up with no key at all.
	 */
	private void replace(String key, List<String> seatIds) {
		redis.execute(new SessionCallback<List<Object>>() {
			@Override
			@SuppressWarnings("unchecked")
			public <K, V> List<Object> execute(RedisOperations<K, V> operations) throws DataAccessException {
				RedisOperations<String, String> strings = (RedisOperations<String, String>) operations;
				strings.multi();
				strings.delete(key);
				if (!seatIds.isEmpty()) {
					strings.opsForSet().add(key, seatIds.toArray(String[]::new));
				}
				return strings.exec();
			}
		});
	}
}
