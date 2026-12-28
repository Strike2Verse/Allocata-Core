package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Checks the migration that fills {@code events.venue_name}: it builds the database as it was before it, adds rows,
 * then runs it. A throwaway Postgres container, so the real local database is never touched. All data is fake.
 */
@Testcontainers
class VenueBackfillTest {

	// Same image as docker-compose.yml, so the test matches the real database.
	@Container
	static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");

	@Test
	void rowsWithoutANewNameGetTheOldOneAndOthersAreLeftAlone() throws Exception {
		migrateTo("26");
		try (Connection connection = DriverManager.getConnection(
				POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
				Statement statement = connection.createStatement()) {
			statement.execute("INSERT INTO tenants (name, slug) VALUES ('Test Tenant', 'test-tenant')");
			// One row as it was written before the column existed, and one that has a value of its own already.
			statement.execute("INSERT INTO events (tenant_id, name, venue, venue_name, starts_at) "
					+ "SELECT id, 'A Old Show', 'Old Hall', NULL, now() FROM tenants");
			statement.execute("INSERT INTO events (tenant_id, name, venue, venue_name, starts_at) "
					+ "SELECT id, 'B New Show', 'Old Hall', 'Kept Hall', now() FROM tenants");

			migrateTo("27");

			List<String> names = new ArrayList<>();
			try (ResultSet rows = statement.executeQuery("SELECT venue_name FROM events ORDER BY name")) {
				while (rows.next()) {
					names.add(rows.getString(1));
				}
			}
			assertThat(names).containsExactly("Old Hall", "Kept Hall");
		}
	}

	private static void migrateTo(String version) {
		Flyway.configure()
				.dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
				.locations("classpath:db/migration")
				.target(version)
				.load()
				.migrate();
	}
}
