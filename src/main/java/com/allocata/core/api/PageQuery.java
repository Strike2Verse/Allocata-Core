package com.allocata.core.api;

import java.util.Map;
import java.util.TreeSet;

import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;

/**
 * Checks the {@code page}, {@code size} and {@code sort} parameters of a list request. Sorting
 * is allowed only on the fields an endpoint names, so a caller cannot sort by internal columns.
 */
public final class PageQuery {

	public static final String DEFAULT_SIZE = "20";

	static final int MAX_SIZE = 100;

	private PageQuery() {
	}

	/**
	 * @param page counted from 0
	 * @param sort a field name, optionally followed by {@code ,asc} or {@code ,desc}
	 * @param fields the allowed sort fields: the name in the API, then the name in the entity
	 */
	public static Pageable of(int page, int size, String sort, Map<String, String> fields) {
		if (size < 1 || size > MAX_SIZE) {
			throw invalid("size must be between 1 and " + MAX_SIZE);
		}
		if (page < 0 || (long) page * size > Integer.MAX_VALUE) {
			throw invalid("page is out of range");
		}

		String[] parts = sort.split(",", -1);
		String property = fields.get(parts[0]);
		if (property == null) {
			throw invalid("sort must be one of " + new TreeSet<>(fields.keySet()));
		}

		Sort.Direction direction = Sort.Direction.ASC;
		if (parts.length == 2 && parts[1].equals("desc")) {
			direction = Sort.Direction.DESC;
		}
		else if (parts.length > 2 || (parts.length == 2 && !parts[1].equals("asc"))) {
			throw invalid("sort direction must be asc or desc");
		}

		// Rows with equal values need a fixed order, or one could show up on two pages.
		return PageRequest.of(page, size, Sort.by(direction, property).and(Sort.by("id")));
	}

	private static ApiException invalid(String message) {
		return new ApiException(ErrorCode.VALIDATION_FAILED, message);
	}
}
