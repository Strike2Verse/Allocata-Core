package com.allocata.core;

import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.allocata.core.event.Event;
import com.allocata.core.event.EventRepository;
import com.allocata.core.security.TokenService;
import com.allocata.core.tenant.Tenant;
import com.allocata.core.tenant.TenantRepository;
import com.allocata.core.user.User;
import com.allocata.core.user.UserRole;
import com.jayway.jsonpath.JsonPath;

/**
 * The event and seat endpoints from end to end: real requests with a real token, through
 * security, validation and the services, down to a throwaway database. Every test makes its
 * own tenants, so tests cannot see each other's rows. All data is fake.
 */
@SpringBootTest(properties = "allocata.jwt.secret=test-only-secret-with-at-least-32-characters")
@AutoConfigureMockMvc
@Testcontainers
class CatalogTest {

	// Same image as docker-compose.yml, so the test matches the real database.
	@Container
	static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");

	/** Points the app and Flyway at the container instead of the local stack. */
	@DynamicPropertySource
	static void databaseProperties(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
		registry.add("spring.datasource.username", POSTGRES::getUsername);
		registry.add("spring.datasource.password", POSTGRES::getPassword);
		registry.add("spring.flyway.url", POSTGRES::getJdbcUrl);
		registry.add("spring.flyway.user", POSTGRES::getUsername);
		registry.add("spring.flyway.password", POSTGRES::getPassword);
	}

	@Autowired
	private MockMvc mockMvc;

	@Autowired
	private TokenService tokens;

	@Autowired
	private TenantRepository tenants;

	@Autowired
	private EventRepository events;

	// Roles

	@Test
	void adminCreatesADraftEventAndReadsItBack() throws Exception {
		String admin = token(newTenant(), UserRole.ADMIN);

		String body = create("/admin/events", admin, eventJson("Test Show", inDays(30)))
				.andExpect(status().isCreated())
				.andExpect(jsonPath("$.data.name").value("Test Show"))
				.andExpect(jsonPath("$.data.status").value("DRAFT"))
				.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
		String id = JsonPath.read(body, "$.data.id");

		read("/events/" + id, admin)
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.data.venue").value("Test Hall"));
	}

	@Test
	void buyerCannotCreateEventsOrSeats() throws Exception {
		Tenant tenant = newTenant();
		Event event = onSaleEvent(tenant, "Test Show", 30);
		String buyer = token(tenant, UserRole.BUYER);

		create("/admin/events", buyer, eventJson("Test Show", inDays(30)))
				.andExpect(status().isForbidden());
		create(seatsOf(event), buyer, seatJson("A1", 5000))
				.andExpect(status().isForbidden());
	}

	@Test
	void listingWithoutATokenIsUnauthorized() throws Exception {
		mockMvc.perform(get("/events")).andExpect(status().isUnauthorized());
	}

	// Drafts and tenants

	@Test
	void buyerDoesNotSeeDraftEventsOrTheirSeats() throws Exception {
		Tenant tenant = newTenant();
		Event draft = draftEvent(tenant, "Hidden Show", 10);
		onSaleEvent(tenant, "Open Show", 20);
		String buyer = token(tenant, UserRole.BUYER);

		read("/events", buyer)
				.andExpect(jsonPath("$.data.total_items").value(1))
				.andExpect(jsonPath("$.data.items[*].name", contains("Open Show")));
		read("/events/" + draft.getId(), buyer).andExpect(status().isNotFound());
		read(seatsOf(draft), buyer).andExpect(status().isNotFound());

		read("/events", token(tenant, UserRole.ADMIN))
				.andExpect(jsonPath("$.data.total_items").value(2));
	}

	@Test
	void anotherTenantCannotSeeOrChangeAnEvent() throws Exception {
		Event event = onSaleEvent(newTenant(), "Their Show", 30);
		String otherAdmin = token(newTenant(), UserRole.ADMIN);

		read("/events", otherAdmin).andExpect(jsonPath("$.data.total_items").value(0));
		read("/events/" + event.getId(), otherAdmin).andExpect(status().isNotFound());
		read(seatsOf(event), otherAdmin).andExpect(status().isNotFound());
		create(seatsOf(event), otherAdmin, seatJson("A1", 5000)).andExpect(status().isNotFound());
	}

	// Validation

	@Test
	void eventWithABlankNameOrAPastDateIsRejected() throws Exception {
		String admin = token(newTenant(), UserRole.ADMIN);

		create("/admin/events", admin, eventJson(" ", inDays(30)))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"))
				.andExpect(jsonPath("$.error.message", containsString("name")));
		create("/admin/events", admin, eventJson("Test Show", inDays(-1)))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.error.message", containsString("starts_at")));

		read("/events", admin).andExpect(jsonPath("$.data.total_items").value(0));
	}

	@Test
	void seatWithABlankLabelOrABadPriceIsRejected() throws Exception {
		Tenant tenant = newTenant();
		Event event = draftEvent(tenant, "Test Show", 30);
		String admin = token(tenant, UserRole.ADMIN);

		create(seatsOf(event), admin, seatJson("", 5000))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.error.message", containsString("label")));
		create(seatsOf(event), admin, seatJson("A1", -1))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.error.message", containsString("price_cents")));
		create(seatsOf(event), admin, "{\"label\": \"A1\"}")
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.error.message", containsString("price_cents")));
	}

	@Test
	void seatLabelCannotRepeatInTheSameEvent() throws Exception {
		Tenant tenant = newTenant();
		Event event = draftEvent(tenant, "Test Show", 30);
		Event otherEvent = draftEvent(tenant, "Other Show", 31);
		String admin = token(tenant, UserRole.ADMIN);

		create(seatsOf(event), admin, seatJson("A1", 5000)).andExpect(status().isCreated());
		create(seatsOf(event), admin, seatJson("A1", 3000))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));
		create(seatsOf(otherEvent), admin, seatJson("A1", 5000)).andExpect(status().isCreated());
	}

	// Paging and sorting

	@Test
	void eventsComeInPagesSoonestFirstOrAsAsked() throws Exception {
		Tenant tenant = newTenant();
		onSaleEvent(tenant, "Bravo", 10);
		onSaleEvent(tenant, "Charlie", 20);
		onSaleEvent(tenant, "Alpha", 30);
		String buyer = token(tenant, UserRole.BUYER);

		read("/events?size=2", buyer)
				.andExpect(jsonPath("$.data.items[*].name", contains("Bravo", "Charlie")))
				.andExpect(jsonPath("$.data.page").value(0))
				.andExpect(jsonPath("$.data.size").value(2))
				.andExpect(jsonPath("$.data.total_items").value(3))
				.andExpect(jsonPath("$.data.total_pages").value(2));
		read("/events?size=2&page=1", buyer)
				.andExpect(jsonPath("$.data.items[*].name", contains("Alpha")));
		read("/events?sort=name,desc", buyer)
				.andExpect(jsonPath("$.data.items[*].name", contains("Charlie", "Bravo", "Alpha")));
	}

	@Test
	void seatsSortByLabelOrPrice() throws Exception {
		Tenant tenant = newTenant();
		Event event = draftEvent(tenant, "Test Show", 30);
		String admin = token(tenant, UserRole.ADMIN);
		create(seatsOf(event), admin, seatJson("B1", 3000)).andExpect(status().isCreated());
		create(seatsOf(event), admin, seatJson("A1", 5000)).andExpect(status().isCreated());

		read(seatsOf(event), admin)
				.andExpect(jsonPath("$.data.items[*].label", contains("A1", "B1")));
		read("/events/" + event.getId() + "/seats?sort=price_cents", admin)
				.andExpect(jsonPath("$.data.items[*].label", contains("B1", "A1")));
	}

	@Test
	void badPagingSettingsAreRejected() throws Exception {
		String admin = token(newTenant(), UserRole.ADMIN);

		for (String query : new String[] { "size=0", "size=101", "page=-1", "page=abc", "sort=tenantId",
				"sort=name,sideways" }) {
			read("/events?" + query, admin)
					.andExpect(status().isBadRequest())
					.andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));
		}
	}

	// Helpers

	private Tenant newTenant() {
		return tenants.save(new Tenant("Test Tenant", "tenant-" + UUID.randomUUID()));
	}

	private Event draftEvent(Tenant tenant, String name, int daysFromNow) {
		return events.save(new Event(tenant.getId(), name, "Test Hall", inDays(daysFromNow)));
	}

	private Event onSaleEvent(Tenant tenant, String name, int daysFromNow) {
		Event event = new Event(tenant.getId(), name, "Test Hall", inDays(daysFromNow));
		event.putOnSale();
		return events.save(event);
	}

	private static Instant inDays(int days) {
		return Instant.now().plus(days, ChronoUnit.DAYS);
	}

	/** A real signed token for a made-up user of this tenant and role. */
	private String token(Tenant tenant, UserRole role) {
		User user = new User(tenant.getId(), "user@example.com", role);
		ReflectionTestUtils.setField(user, "id", UUID.randomUUID());
		return tokens.issue(user);
	}

	private static String seatsOf(Event event) {
		return "/events/" + event.getId() + "/seats";
	}

	private static String eventJson(String name, Instant startsAt) {
		return "{\"name\": \"" + name + "\", \"venue\": \"Test Hall\", \"starts_at\": \"" + startsAt + "\"}";
	}

	private static String seatJson(String label, int priceCents) {
		return "{\"label\": \"" + label + "\", \"price_cents\": " + priceCents + "}";
	}

	private ResultActions read(String url, String token) throws Exception {
		return mockMvc.perform(get(url).header(HttpHeaders.AUTHORIZATION, "Bearer " + token));
	}

	/** Posts JSON. Seat paths are under {@code /admin}, so it is added when missing. */
	private ResultActions create(String url, String token, String json) throws Exception {
		String adminUrl = url.startsWith("/admin") ? url : "/admin" + url;
		return mockMvc.perform(post(adminUrl)
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
				.contentType(MediaType.APPLICATION_JSON)
				.content(json));
	}
}
