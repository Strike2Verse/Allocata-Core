package com.allocata.core.settlement;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface SettlementRepository extends JpaRepository<Settlement, UUID> {

	/** A day of a tenant is settled at most once, so there is at most one. */
	Optional<Settlement> findByTenantIdAndDay(UUID tenantId, LocalDate day);

	/**
	 * The tenants and days (in UTC) that have a charge made before {@code before} and no settlement, oldest
	 * day first. The day and the tenant come back as text and are turned into types here, so the result does
	 * not depend on how the driver returns a date.
	 */
	@Query(nativeQuery = true, value = """
			select distinct cast(c.tenant_id as text), to_char(c.created_at at time zone 'UTC', 'YYYY-MM-DD')
			from charges c
			where c.created_at < cast(:before as timestamptz)
			and not exists (
				select 1 from settlements s
				where s.tenant_id = c.tenant_id and s.day = cast(c.created_at at time zone 'UTC' as date))
			order by 2, 1
			""")
	List<Object[]> findDueDayRows(@Param("before") Instant before);

	default List<DueDay> findDueDays(Instant before) {
		return findDueDayRows(before).stream()
				.map(row -> new DueDay(UUID.fromString((String) row[0]), LocalDate.parse((String) row[1])))
				.toList();
	}
}
