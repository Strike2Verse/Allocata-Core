package com.allocata.core.hold;

import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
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
 * Copies the free seats and the holders (buyers with an active or paid hold) of every event on sale from the database into Redis
 * when the app starts. The database is the record; the sets are rebuilt from it each time.
 *
 * <p>It runs before the web server starts, so no request can hold a seat while the sets are
 * being rebuilt. The demo seed has already run by then. If Redis cannot be reached the app
 * does not start.
 *
 * <p>Seats offered while the app runs go through {@link FreeSeats}.
 */
@Component
public class FreeSeatLoader implements SmartLifecycle {

	private static final Logger log = LoggerFactory.getLogger(FreeSeatLoader.class);

	/**
	 * A buyer holds one seat per event, also after paying for it. Paying never touches Redis, so a
	 * buyer who paid stays in the set while the app runs, and a restart must keep them there. Only
	 * a hold that ended (expired or released) lets the buyer go.
	 */
	private static final List<HoldStatus> HOLDER_STATUSES = List.of(HoldStatus.ACTIVE, HoldStatus.CONVERTED);

	private final EventRepository events;
	private final SeatRepository seats;
	private final SeatHoldRepository holds;
	private final StringRedisTemplate redis;
	private volatile boolean running;

	public FreeSeatLoader(EventRepository events, SeatRepository seats, SeatHoldRepository holds,
			StringRedisTemplate redis) {
		this.events = events;
		this.seats = seats;
		this.holds = holds;
		this.redis = redis;
	}

	/** Lower phases start first, and the web server has a much higher one. */
	@Override
	public int getPhase() {
		return 0;
	}

	@Override
	public void start() {
		load();
		running = true;
	}

	/** Nothing to close; the sets stay in Redis. */
	@Override
	public void stop() {
		running = false;
	}

	@Override
	public boolean isRunning() {
		return running;
	}

	/** Rebuilds both sets of every event on sale. */
	public void load() {
		List<Event> onSale = events.findByStatus(EventStatus.ON_SALE);
		for (Event event : onSale) {
			List<String> freeSeatIds = seats
					.findByTenantIdAndEventIdAndStatus(event.getTenantId(), event.getId(), SeatStatus.AVAILABLE)
					.stream()
					.map(Seat::getId)
					.map(Object::toString)
					.toList();
			List<String> holderIds = holds
					.findUserIdsByEventAndStatusIn(event.getTenantId(), event.getId(), HOLDER_STATUSES)
					.stream()
					.map(Object::toString)
					.toList();
			replace(FreeSeatKeys.forEvent(event.getTenantId(), event.getId()), freeSeatIds);
			replace(HoldKeys.forEvent(event.getTenantId(), event.getId()), holderIds);
		}
		log.info("Loaded the free seats and holders of {} events into Redis", onSale.size());
	}

	/**
	 * Swaps the whole set in one Redis transaction, so no reader sees it half filled and no
	 * old id stays behind. With no ids there is no key at all.
	 */
	private void replace(String key, List<String> ids) {
		redis.execute(new SessionCallback<List<Object>>() {
			@Override
			@SuppressWarnings("unchecked")
			public <K, V> List<Object> execute(RedisOperations<K, V> operations) throws DataAccessException {
				RedisOperations<String, String> strings = (RedisOperations<String, String>) operations;
				strings.multi();
				strings.delete(key);
				if (!ids.isEmpty()) {
					strings.opsForSet().add(key, ids.toArray(String[]::new));
				}
				return strings.exec();
			}
		});
	}
}
